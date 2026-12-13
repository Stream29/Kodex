@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentExecutor
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.MessagePhase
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
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Linux Native covers real PTYs; this JVM transport fixture uses pipes on the daemon side. */
internal class PipeShellFixtureExecutor(
    private val implementation: ClientAgentExecutor,
) : ClientAgentExecutor by implementation {
    override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult = implementation.execute(
        callId,
        agentId,
        if (operation is EnvironmentOperation.SpawnTerminal) operation.copy(tty = false) else operation,
        injectedEnv,
    )
}

private object RemoteToolStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused")
}

private fun ResponsesApiRequest.degradedNotice(): String =
    input.filterIsInstance<ResponseItem.Message>()
        .flatMap { it.content.filterIsInstance<ContentItem.InputText>() }
        .singleOrNull { "<degraded_context>" in it.text }
        ?.text.orEmpty()

private fun scriptedToolCall(
    step: Int,
    callId: String,
    name: String,
    arguments: String,
    responseId: String = "resp-$step",
) = flowOf(
    ResponsesStreamEvent.OutputItemDone(
        0,
        ResponseItem.FunctionCall(id = ResponseItemId("fc-$step"), callId = callId, name = name, arguments = arguments),
    ),
    ResponsesStreamEvent.Completed(Response(id = responseId, endTurn = false)),
)

val cloudRemoteToolExecutionEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("A running Turn applies a user-authorized daemon switch and executes on the new host over private-CA WSS") {
        val services = CloudTestServices.fromEnvironment()
        val pgEnv = services.postgres
        withTimeout(120.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-remote-tools-e2e-").toFile()
            val serverWorkspace = File(tempRoot, "cloud-host-workspace").apply { mkdirs() }
            val remoteWorkspace = File(tempRoot, "remote-agent-workspace").apply { mkdirs() }
            val remoteSubdir = File(remoteWorkspace, "subproject").apply { mkdirs() }
            val recoveryWorkspace = File(tempRoot, "recovery-workspace").apply { mkdirs() }
            File(recoveryWorkspace, "AGENTS.md").writeText("RECOVERY_DAEMON_CONTEXT_317\n")
            val remoteEnvId = EnvironmentId("env-remote-node")
            val recoveryEnvId = EnvironmentId("env-recovery-node")
            val authorizedRequest = "Run the remote verification suite. If the primary daemon goes offline, " +
                "switch this Session to Recovery Node at ${recoveryWorkspace.absolutePath}."
            val certFile = File(tempRoot, "ca-server.crt")
            val keyFile = File(tempRoot, "ca-server.key")
            runOpenSsl(
                "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", keyFile.absolutePath,
                "-out", certFile.absolutePath,
                "-days", "1",
                "-subj", "/CN=127.0.0.1",
                "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost",
            )

            // Seed remote AGENTS.md, SKILL.md, and sample PNG ONLY in remoteWorkspace (never in serverWorkspace).
            File(remoteWorkspace, "AGENTS.md").writeText("# Remote Agents\nREMOTE_AGENTS_SENTINEL_991\n")
            val skillDir = File(remoteWorkspace, ".agents/skills/remote-demo").apply { mkdirs() }
            File(skillDir, "SKILL.md").writeText(
                """
                ---
                name: remote-demo-skill
                description: REMOTE_SKILL_SENTINEL_992
                ---
                Body of remote demo skill.
                """.trimIndent(),
            )
            val pngFile = File(remoteWorkspace, "diagram.png")
            val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(0, 0, 0xFF112233.toInt())
            }
            check(ImageIO.write(img, "png", pngFile)) { "Failed to write sample PNG" }

            val schemaName = "remote_e2e_${Random.nextLong().toULong().toString(16)}"
            val adminConfig = PostgresConfig(
                host = pgEnv.host,
                port = pgEnv.port,
                database = pgEnv.db,
                schema = "public",
                sslMode = PostgresSslMode.Disable,
            )
            val appCreds = PostgresCredentials(pgEnv.user, pgEnv.password)
            val roCreds = PostgresCredentials(pgEnv.roUser, pgEnv.roPassword)
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction {
                    exec("""CREATE SCHEMA "$schemaName"""")
                }
            }

            try {
                PostgresDatabase.open(adminConfig.copy(schema = schemaName), appCreds, roCreds).use { database ->
                    ensureKodexCloudPostgresSchema(database)
                    grantReadOnlySqlRole(database, pgEnv.roUser, enforceReadOnlyRole = false)

                    val tokenStore = PostgresDeviceTokenStore(database)
                    val oauthHub = CloudOAuthCallbackHub()

                    val capturedRequests = CopyOnWriteArrayList<ResponsesApiRequest>()
                    val rootTurnStep = AtomicInteger(0)
                    val childTurnFinished = CompletableDeferred<Unit>()
                    val interactiveSessionReady = CompletableDeferred<EnvironmentTerminalRef>()
                    val interactiveStdoutCaptured = CompletableDeferred<String>()
                    val disconnectStartedFile = File(recoveryWorkspace, "inflight-started.pid")
                    val readyForOfflineTest = CompletableDeferred<Unit>()
                    val offlineTestReady = CompletableDeferred<Unit>()
                    val readyForReconfigure = CompletableDeferred<Unit>()

                    val openAiClient: OpenAiClient = mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        createResponse { request ->
                            val serializedInput = request.input.toString()
                            if (serializedInput.contains("SUBAGENT_BOOTSTRAP_PROMPT")) {
                                childTurnFinished.complete(Unit)
                                return@createResponse flowOf(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        ResponseItem.Message(
                                            id = ResponseItemId("msg-child"),
                                            role = MessageRole.Assistant,
                                            content = listOf(ContentItem.OutputText("child complete")),
                                            phase = MessagePhase.FinalAnswer,
                                        ),
                                    ),
                                    ResponsesStreamEvent.Completed(Response(id = "resp-child", endTurn = true)),
                                )
                            }
                            if (serializedInput.contains("Your turn ended, but you have not marked this subagent complete.")) {
                                return@createResponse flow {
                                    delay(50L)
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.Message(
                                                id = ResponseItemId("msg-child-reminder"),
                                                role = MessageRole.Assistant,
                                                content = listOf(ContentItem.OutputText("child still waiting for completion")),
                                                phase = MessagePhase.FinalAnswer,
                                            ),
                                        ),
                                    )
                                    emit(ResponsesStreamEvent.Completed(Response(id = "resp-child", endTurn = true)))
                                }
                            }
                            if (serializedInput.contains("completed (success)") && !serializedInput.contains("Run the remote verification suite")) {
                                return@createResponse flowOf(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        ResponseItem.Message(
                                            id = ResponseItemId("msg-parent-subagent-noted"),
                                            role = MessageRole.Assistant,
                                            content = listOf(ContentItem.OutputText("child completion noted")),
                                            phase = MessagePhase.FinalAnswer,
                                        ),
                                    ),
                                    // Empty response id so the subsequent authorizedRequest rebuilds the full context prefix.
                                    ResponsesStreamEvent.Completed(Response(id = "", endTurn = true)),
                                )
                            }

                            capturedRequests.add(request)
                            when (val step = rootTurnStep.incrementAndGet()) {
                                1 -> {
                                    val args = buildJsonObject {
                                        put(
                                            "cmd",
                                            "printf '%s|%s|%s' \"\$KODEX_BACKEND_URL\" \"\$KODEX_AGENT_ID\" \"\$KODEX_INVOCATION_ID\"",
                                        )
                                        put("name", "Check remote shell env")
                                        put("timeout", 5)
                                    }.toString()
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-1"),
                                                callId = "call-env-check",
                                                name = SpawnTerminalTools.Name,
                                                arguments = args,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-1", endTurn = false)),
                                    )
                                }

                                2 -> {
                                    val interactiveArgs = buildJsonObject {
                                        put("cmd", "read line && printf 'STDIN_ECHO:%s\\n' \"\$line\"")
                                        put("name", "Interactive remote shell")
                                        put("timeout", 0)
                                    }.toString()
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-2"),
                                                callId = "call-interactive-start",
                                                name = SpawnTerminalTools.Name,
                                                arguments = interactiveArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-2", endTurn = false)),
                                    )
                                }

                                3 -> {
                                    // The same opaque reference addresses CLI controls and the built-in wait.
                                    val lastOutput = request.input.filterIsInstance<ResponseItem.FunctionCallOutput>()
                                        .last { it.callId == "call-interactive-start" }
                                    val outputJson = Json.parseToJsonElement(
                                        assertIs<FunctionCallOutputBody.Text>(lastOutput.output.body).text,
                                    ).jsonObject
                                    assertFalse("session_id" in outputJson)
                                    val terminalId = EnvironmentTerminalRef(outputJson.getValue("terminal_id").jsonPrimitive.content)
                                    interactiveSessionReady.complete(terminalId)

                                    val awaitArgs = """{"message":"Wait for interactive shell","timeout":10}"""
                                    val patchInput = """
                                        *** Begin Patch
                                        *** Add File: created-remotely.txt
                                        +line-one
                                        +line-two
                                        *** End Patch
                                    """.trimIndent()
                                    val mediaArgs = buildJsonObject {
                                        put("path", "diagram.png")
                                    }.toString()

                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.CustomToolCall(
                                                id = ResponseItemId("fc-3a"),
                                                callId = "call-patch-ok",
                                                name = ApplyPatchTools.Name,
                                                input = patchInput,
                                            ),
                                        ),
                                        ResponsesStreamEvent.OutputItemDone(
                                            1,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-3b"),
                                                callId = "call-media-ok",
                                                name = ReadMediaTools.Name,
                                                arguments = mediaArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.OutputItemDone(
                                            2,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-3c"),
                                                callId = "call-await-terminal",
                                                name = "await_event",
                                                arguments = awaitArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-3", endTurn = false)),
                                    )
                                }

                                4 -> flow {
                                    val wait = request.input.filterIsInstance<ResponseItem.FunctionCallOutput>()
                                        .last { it.callId == "call-await-terminal" }
                                    val wake = Json.decodeFromString(
                                        AwaitEventOutput.serializer(), assertIs<FunctionCallOutputBody.Text>(wait.output.body).text,
                                    )
                                    assertFalse(wake.timedOut)
                                    readyForOfflineTest.complete(Unit)
                                    offlineTestReady.await()
                                    val offlineExecArgs = buildJsonObject {
                                        put("cmd", "echo SHOULD_NOT_DISPATCH")
                                        put("name", "Offline exec")
                                        put("timeout", 2)
                                    }.toString()
                                    val offlinePatch = """
                                        *** Begin Patch
                                        *** Add File: offline-never.txt
                                        +nope
                                        *** End Patch
                                    """.trimIndent()
                                    val offlineMediaArgs = buildJsonObject {
                                        put("path", "diagram.png")
                                    }.toString()
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-4a"),
                                                callId = "call-offline-exec",
                                                name = SpawnTerminalTools.Name,
                                                arguments = offlineExecArgs,
                                            ),
                                        ),
                                    )
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            1,
                                            ResponseItem.CustomToolCall(
                                                id = ResponseItemId("fc-4b"),
                                                callId = "call-offline-patch",
                                                name = ApplyPatchTools.Name,
                                                input = offlinePatch,
                                            ),
                                        ),
                                    )
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            2,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-4c"),
                                                callId = "call-offline-media",
                                                name = ReadMediaTools.Name,
                                                arguments = offlineMediaArgs,
                                            ),
                                        ),
                                    )
                                    // No provider-side continuation: the next request must rebuild the
                                    // context prefix against the now-offline workspace.
                                    emit(ResponsesStreamEvent.Completed(Response(id = "", endTurn = false)))
                                }

                                5 -> flow {
                                    val notice = request.degradedNotice()
                                    assertTrue("<online_environment_names>" in notice, "Offline request must include a fresh context prefix")
                                    assertTrue("<environment_name>Recovery Node</environment_name>" in notice)
                                    assertFalse("<bound_environment_id>" in notice)
                                    assertFalse(remoteEnvId.value in notice)
                                    assertFalse(recoveryEnvId.value in notice)
                                    assertFalse("Remote Linux Node" in notice)
                                    assertFalse(serializedInput.contains("REMOTE_AGENTS_SENTINEL_991"))
                                    assertTrue(request.input.filterIsInstance<ResponseItem.Message>().any { message ->
                                        message.role == MessageRole.User && ContentItem.InputText(authorizedRequest) in message.content
                                    })
                                    readyForReconfigure.complete(Unit)
                                    kotlinx.coroutines.awaitCancellation() // A61 preempts the in-flight model request.
                                }

                                6 -> {
                                    assertTrue(serializedInput.contains("RECOVERY_DAEMON_CONTEXT_317"))
                                    assertFalse(serializedInput.contains("REMOTE_AGENTS_SENTINEL_991"))
                                    assertTrue("Recovery Node:${recoveryWorkspace.canonicalPath}" in serializedInput)
                                    assertTrue(request.degradedNotice().isEmpty())
                                    scriptedToolCall(6, "call-recovery-exec", SpawnTerminalTools.Name, buildJsonObject {
                                        put("cmd", "pwd")
                                        put("name", "Confirm recovery directory")
                                        put("timeout", 5)
                                    }.toString())
                                }

                                7 -> {
                                    val slowArgs = buildJsonObject {
                                        put(
                                            "cmd",
                                            "echo \$\$ > '${disconnectStartedFile.absolutePath}' && sleep 30",
                                        )
                                        put("name", "Mid-flight disconnect command")
                                        put("timeout", 10)
                                    }.toString()
                                    scriptedToolCall(7, "call-midflight-drop", SpawnTerminalTools.Name, slowArgs, responseId = "")
                                }

                                8 -> {
                                    val notice = request.degradedNotice()
                                    assertFalse("<bound_environment_id>" in notice)
                                    assertFalse(recoveryEnvId.value in notice)
                                    assertTrue("(none)" in notice)
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.Message(
                                                id = ResponseItemId("msg-final"),
                                                role = MessageRole.Assistant,
                                                content = listOf(ContentItem.OutputText("all remote tool checks verified")),
                                                phase = MessagePhase.FinalAnswer,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-8", endTurn = true)),
                                    )
                                }

                                else -> error("Unexpected root turn step $step")
                            }
                        }
                    }

                    val sharedRedis = SharedRedisClient.open(RedisConnectionConfig(uri = services.redisUri))
                    val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher, sharedRedis = sharedRedis)
                    val turnPrefix = "remote-tools:${UUID.randomUUID()}"
                    val wakeupKey = "$turnPrefix:wakeups"
                    val turnStore = RedisTurnStore(client = sharedRedis, keyPrefix = turnPrefix, wakeupStreamKey = wakeupKey)
                    val wakeups = RedisTurnWakeups(sharedClient = sharedRedis, streamKey = wakeupKey)
                    try {
                    withBackendServicesWithPersistence(
                        home = Path(File(tempRoot, "home").absolutePath),
                        codexHome = Path(File(tempRoot, "codex").absolutePath),
                        agentsHome = Path(File(tempRoot, "agents").absolutePath),
                        defaults = defaultBackendSettings().copy(
                            sessionTitle = SessionTitleSettings(),
                            newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model"))),
                        ),
                        providerRepository = cloudTestProviderRepository(),
                        createLoginClient = { RemoteToolStubLoginClient },
                        createClient = { openAiClient },
                        turnStore = turnStore,
                        openOAuthListener = { scope, target, candidates ->
                            oauthHub.openListener(scope, target, candidates)
                        },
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
                        val serverConfig = CloudBackendServerConfig(
                            host = "127.0.0.1",
                            port = 0,
                            turnKeyPrefix = turnPrefix,
                            tls = CloudTlsConfig(
                                certificatePath = certFile.absolutePath,
                                privateKeyPath = keyFile.absolutePath,
                            ),
                        )
                        withCloudBackendServer(
                            protocolVersion = TestBusinessProtocolVersion,
                            config = serverConfig,
                            database = database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = { true },
                            checkTurnWakeupWorkerReady = { true },
                            environmentBridge = environmentBridge,
                            turnStore = turnStore,
                            turnWakeupSource = wakeups.asTurnWakeupSource(),
                            sharedRedis = sharedRedis,
                        ) { handle ->
                            val baseHttps = "https://127.0.0.1:${handle.boundPort}"

                            val frontendToken = tokenStore.createToken(
                                label = "cli-frontend",
                                role = TokenRole.FrontendClient,
                            )
                            val envAgentToken = tokenStore.createToken(
                                label = "remote-node",
                                role = TokenRole.EnvironmentAgent,
                                boundEnvironmentId = remoteEnvId,
                            )
                            val recoveryToken = tokenStore.createToken(
                                label = "recovery-node",
                                role = TokenRole.EnvironmentAgent,
                                boundEnvironmentId = recoveryEnvId,
                            )

                            val agentConfig = ClientAgentConfig(
                                backendUrl = baseHttps,
                                token = envAgentToken.plaintextToken,
                                environmentId = remoteEnvId,
                                displayName = "Remote Linux Node",
                            )

                            val rpcHttpClient = newRemoteToolTrustingClient(certFile)

                            val initialExec = DefaultClientAgentExecutor(
                                defaultWorkingDirectory = Path(remoteWorkspace.absolutePath),
                            )
                            val initialDaemon = ClientAgentDaemon(
                                protocolVersion = CloudBackendBuildInfo.version,
                                config = agentConfig,
                                executor = PipeShellFixtureExecutor(initialExec),
                                httpClient = rpcHttpClient,
                            )
                            var exec1: DefaultClientAgentExecutor? = initialExec
                            var daemon1: ClientAgentDaemon? = initialDaemon
                            var exec2: DefaultClientAgentExecutor? = null
                            var daemon2: ClientAgentDaemon? = null

                            try {
                                initialDaemon.start()
                                withTimeout(15.seconds) {
                                    initialDaemon.state.first { it is ClientAgentSessionState.Connected }
                                }
                                val recoveryExec = DefaultClientAgentExecutor(
                                    defaultWorkingDirectory = Path(recoveryWorkspace.absolutePath),
                                ).also { exec2 = it }
                                val recoveryDaemon = ClientAgentDaemon(
                                    protocolVersion = CloudBackendBuildInfo.version,
                                    config = agentConfig.copy(
                                        token = recoveryToken.plaintextToken,
                                        environmentId = recoveryEnvId,
                                        displayName = "Recovery Node",
                                    ),
                                    executor = PipeShellFixtureExecutor(recoveryExec),
                                    httpClient = rpcHttpClient,
                                ).also { daemon2 = it }
                                recoveryDaemon.start()

                                withTestBearerBusiness(baseHttps, frontendToken.plaintextToken, certFile) { ports ->
                                    val globalRpc = ports.global
                                    val turns = ports.turns

                                    withTimeout(15.seconds) {
                                        globalRpc.getEnvironmentsFlow().first { list ->
                                            setOf(remoteEnvId, recoveryEnvId).all { id ->
                                                list.any { it.environmentId == id && it.status == EnvironmentStatus.Online }
                                            }
                                        }
                                    }
                                    // 1. Remote directory validation and listing over GlobalBusiness with environmentId
                                    val validatedDir = globalRpc.validateDirectory(
                                        DirectoryQuery(
                                            path = "subproject",
                                            launchBaseDirectory = remoteWorkspace.absolutePath,
                                            environmentId = remoteEnvId.value,
                                        ),
                                    )
                                    assertEquals(
                                        DirectoryValidationResult.Directory(remoteSubdir.canonicalPath),
                                        validatedDir,
                                    )

                                    val listedDirs = assertIs<DirectoryListResult.Directories>(
                                        globalRpc.listDirectories(
                                            DirectoryQuery(
                                                path = ".",
                                                launchBaseDirectory = remoteWorkspace.absolutePath,
                                                environmentId = remoteEnvId.value,
                                            ),
                                        ),
                                    )
                                    assertTrue(listedDirs.children.any { it.name == "subproject" })

                                    // 2. Spawn session bound to remoteEnvId
                                    val spawned = assertIs<SessionSpawnResult.Created>(
                                        globalRpc.spawnSession(
                                            SessionSpawnRequest(
                                                cwd = AgentCwd(remoteEnvId.value, remoteWorkspace.absolutePath),
                                            ),
                                        ),
                                    )
                                    val rootAgentId: AgentId = spawned.rootAgentId
                                    assertEquals(
                                        remoteEnvId.value,
                                        services.sessionRepository.getAgentCwd(rootAgentId)?.environmentId,
                                    )
                                    val remoteGroup = UnifiedSessionGroupQuery(
                                        remoteEnvId.value, remoteWorkspace.canonicalPath, includeArchived = true, limit = 20,
                                    )
                                    val groupPage = globalRpc.listUnifiedSessionsInGroup(remoteGroup)
                                    val catalogEntry = groupPage.entries.single { it.rootAgentId == rootAgentId }
                                    assertEquals(remoteEnvId.value, catalogEntry.environmentId)

                                    // 3. Spawn child subagent with remote subdirectory override; inherits environmentId
                                    val parentLease = TurnLeaseId(UUID.randomUUID().toString())
                                    val registry = checkNotNull(handle.agentCliRegistry)
                                    val invocation = services.sessionRepository.open(rootAgentId).runtime.invocationId
                                    val remoteName = globalRpc.getEnvironments().single { it.environmentId == remoteEnvId }.displayName
                                    turnStore.startTurn(rootAgentId, parentLease)
                                    val subSpawn = try {
                                        val credential = registry.issue(
                                            AgentCliHostKey(rootAgentId, invocation, remoteEnvId,
                                                checkNotNull(handle.environmentHub.activeGeneration(remoteEnvId))),
                                        )
                                        TestCloudCliCommands(rpcHttpClient, baseHttps, credential.plaintextToken).run(
                                            "agent", "spawn", "--name", "remote-worker", "--message", "SUBAGENT_BOOTSTRAP_PROMPT",
                                            "--cwd", "$remoteName:${remoteSubdir.absolutePath}",
                                        ).spawnedSubagent()
                                    } finally {
                                        registry.revokeByAgent(rootAgentId, invocation)
                                        turnStore.releaseAndWake(rootAgentId, parentLease)
                                    }
                                    assertEquals(
                                        remoteEnvId.value,
                                        services.sessionRepository.getAgentCwd(subSpawn.agentId)?.environmentId,
                                    )
                                    withTimeout(15.seconds) {
                                        childTurnFinished.await()
                                        turns.observeHead(subSpawn.agentId).first { head ->
                                            turns.getStateAt(AgentStatePosition(subSpawn.agentId, head.revertClock, head.headIndex)) ==
                                                AgentStateSnapshot.AssistantFinal
                                        }
                                        val rootBeforeChildComplete = turns.getHead(rootAgentId).headIndex
                                        turns.completeAgent(subSpawn.agentId, io.github.stream29.kodex.rpc.contract.http.BusinessRequests.CompleteAgent())
                                        turns.observeTurnState(subSpawn.agentId).first { it == TurnState.NotActive }
                                        turns.observeHead(rootAgentId).first { head ->
                                            head.headIndex > rootBeforeChildComplete &&
                                                turns.getStateAt(AgentStatePosition(rootAgentId, head.revertClock, head.headIndex)) ==
                                                AgentStateSnapshot.AssistantFinal
                                        }
                                        turns.observeTurnState(rootAgentId).first { it == TurnState.NotActive }
                                    }

                                    // Orchestrate interactive stdin + offline + reconnect/mid-flight-drop phases in background while root turn runs
                                    val orchestratorJob = launch {
                                        val activeShellId = interactiveSessionReady.await()
                                        val term = withTimeout(10.seconds) {
                                            turns.observeHead(rootAgentId).first { head ->
                                                val state = turns.getStateAt(AgentStatePosition(rootAgentId, head.revertClock, head.headIndex))
                                                val pending = when (state) {
                                                    is AgentStateSnapshot.AwaitPending -> state.events
                                                    is AgentStateSnapshot.ToolPending -> state.events.filterIsInstance<PendingAwait>()
                                                    else -> emptyList()
                                                }
                                                pending.any { it.callId == "call-await-terminal" }
                                            }
                                            turns.observeTurnState(rootAgentId).first { it == TurnState.NotActive }
                                            globalRpc.listEnvironmentTerminalsFlow(agentId = rootAgentId)
                                                .first { list -> list.any { it.ref == activeShellId } }
                                                .first { it.ref == activeShellId }
                                        }
                                        globalRpc.writeEnvironmentTerminal(
                                            ref = term.ref,
                                            request = io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest(
                                                chars = "remote-ping\n",
                                                closeInput = true,
                                            ),
                                        )
                                        var combinedSlice = ""
                                        withTimeout(10.seconds) {
                                            while (!combinedSlice.contains("STDIN_ECHO:remote-ping")) {
                                                val slice = globalRpc.readEnvironmentTerminalOutput(
                                                    ref = term.ref,
                                                    offset = 0uL,
                                                    limit = 4096u,
                                                )
                                                combinedSlice = slice.head.decodeToString() + slice.tail.decodeToString()
                                                if (!combinedSlice.contains("STDIN_ECHO:remote-ping")) {
                                                    delay(30L)
                                                }
                                            }
                                        }
                                        interactiveStdoutCaptured.complete(combinedSlice)

                                        readyForOfflineTest.await()
                                        initialDaemon.shutdown("simulate-offline")
                                        withTimeout(10.seconds) {
                                            initialDaemon.state.first { it is ClientAgentSessionState.Closed }
                                        }
                                        initialExec.close()
                                        daemon1 = null
                                        exec1 = null
                                        globalRpc.getEnvironmentsFlow().first { list ->
                                            list.any { it.environmentId == remoteEnvId && it.status == EnvironmentStatus.Offline }
                                        }
                                        offlineTestReady.complete(Unit)
                                        readyForReconfigure.await()
                                        val accepted = TestCloudCliCommands(rpcHttpClient, baseHttps, frontendToken.plaintextToken).run(
                                            "agent", "config", "set", "--agent", rootAgentId.value.toString(),
                                            "--cwd", "Recovery Node:${recoveryWorkspace.absolutePath}",
                                        )
                                        assertEquals(202, accepted.status.value, accepted.body)
                                    }

                                    // After the interactive wake, one admitted Turn sees the offline notice,
                                    // changes daemon as authorized, runs a command and survives a second disconnect.
                                    val recoveryGroup = UnifiedSessionGroupQuery(
                                        recoveryEnvId.value, recoveryWorkspace.canonicalPath, limit = 20,
                                    )
                                    val newPage = globalRpc.unifiedSessionCatalogNonce()
                                    val newPageBaseline = newPage.first()
                                    val newPageChanged = async(start = CoroutineStart.UNDISPATCHED) {
                                        newPage.first { nonce ->
                                            nonce != newPageBaseline &&
                                                globalRpc.listUnifiedSessionsInGroup(recoveryGroup).entries.any { it.rootAgentId == rootAgentId }
                                        }
                                    }
                                    val midflightDropJob = launch {
                                        withTimeout(45.seconds) {
                                            while (!disconnectStartedFile.isFile || disconnectStartedFile.readText().isBlank()) {
                                                delay(25L)
                                            }
                                            // A PID only proves the command started. Wait for the backend
                                            // to register the terminal and park the tool call before disconnecting.
                                            turns.observeHead(rootAgentId).first { head ->
                                                val state = turns.getStateAt(AgentStatePosition(rootAgentId, head.revertClock, head.headIndex))
                                                state is AgentStateSnapshot.AwaitPending &&
                                                    state.events.any { it.callId == "call-midflight-drop" }
                                            }
                                            turns.observeTurnState(rootAgentId).first { it == TurnState.NotActive }
                                        }
                                        val droppedPid = disconnectStartedFile.readText().trim().toLong()
                                        recoveryDaemon.shutdown("simulate-midflight-drop")
                                        recoveryExec.close()
                                        daemon2 = null
                                        exec2 = null
                                        withTimeout(10.seconds) {
                                            while (ProcessHandle.of(droppedPid).map { it.isAlive }.orElse(false)) {
                                                delay(50L)
                                            }
                                            globalRpc.getEnvironmentsFlow().first { list ->
                                                list.any { it.environmentId == recoveryEnvId && it.status == EnvironmentStatus.Offline }
                                            }
                                        }
                                    }
                                    val rootBeforeAuthorized = turns.getHead(rootAgentId).headIndex
                                    val command = TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText(authorizedRequest)))
                                    assertEquals(command.commandId, turns.submit(rootAgentId, command).commandId)
                                    withTimeout(45.seconds) {
                                        turns.observeHead(rootAgentId).first { head ->
                                            head.headIndex > rootBeforeAuthorized &&
                                                turns.getStateAt(AgentStatePosition(rootAgentId, head.revertClock, head.headIndex)) ==
                                                AgentStateSnapshot.AssistantFinal
                                        }
                                        turns.observeTurnState(rootAgentId).first { it == TurnState.NotActive }
                                        newPageChanged.await()
                                    }
                                    orchestratorJob.join()
                                    midflightDropJob.join()

                                    // Verify remote context (AGENTS.md + SKILL.md) was injected into request 1
                                    assertEquals(8, capturedRequests.size)
                                    val firstPromptText = capturedRequests.first().input.toString()
                                    assertTrue(
                                        firstPromptText.contains("REMOTE_AGENTS_SENTINEL_991"),
                                        "Expected remote AGENTS.md content in LLM input",
                                    )
                                    assertTrue(
                                        firstPromptText.contains("remote-demo-skill") &&
                                            firstPromptText.contains("REMOTE_SKILL_SENTINEL_992"),
                                        "Expected remote SKILL.md metadata in LLM input",
                                    )
                                    assertFalse(File(serverWorkspace, "AGENTS.md").exists())
                                    assertFalse(File(serverWorkspace, "created-remotely.txt").exists())
                                    assertEquals(
                                        "line-one\nline-two\n",
                                        File(remoteWorkspace, "created-remotely.txt").readText(),
                                    )
                                    assertFalse(File(remoteWorkspace, "offline-never.txt").exists())

                                    // Verify committed tool events in PostgreSQL storage
                                    val rootStorage = checkNotNull(services.sessionRepository.getAgentStorage(rootAgentId))
                                    val latestIdx = rootStorage.latestIndex()
                                    assertEquals(recoveryEnvId.value, services.sessionRepository.getAgentCwd(rootAgentId)?.environmentId)
                                    assertEquals(remoteEnvId.value, services.sessionRepository.getAgentCwd(subSpawn.agentId)?.environmentId)
                                    assertEquals(rootAgentId, services.sessionRepository.getAgentRecord(subSpawn.agentId)?.parentAgentId)
                                    assertEquals(AgentCwd(recoveryEnvId.value, recoveryWorkspace.canonicalPath), rootStorage.getSettingsAt(latestIdx).cwd)
                                    assertTrue(globalRpc.listUnifiedSessionsInGroup(remoteGroup.copy(includeArchived = false)).entries.isEmpty())
                                    assertEquals(listOf(rootAgentId), globalRpc.listUnifiedSessionsInGroup(recoveryGroup).entries.map { it.rootAgentId })
                                    val commits = rootStorage
                                        .getFirstCommitsIn(0..latestIdx, AgentCommitType.WorkTypes, 200)
                                        .map { it.commit }

                                    val cmdCommits = commits.filterIsInstance<StableSpawnTerminal>()
                                        .associateBy { it.callId }
                                    val recoveryOutput = assertIs<StableSpawnTerminalResult.Output>(
                                        cmdCommits.getValue("call-recovery-exec").result,
                                    ).value.output
                                    assertEquals(recoveryWorkspace.canonicalPath, recoveryOutput.trim())
                                    val envOut = assertIs<StableSpawnTerminalResult.Output>(
                                        cmdCommits.getValue("call-env-check").result,
                                    ).value.output
                                    val shellEnv = envOut.trim().split('|')
                                    assertEquals(3, shellEnv.size, "envOut=<$envOut> result=${cmdCommits.getValue("call-env-check").result}")
                                    assertEquals(listOf(baseHttps, rootAgentId.value.toString()), shellEnv.take(2))
                                    // The session spawn receipt has no live invocation; the worker supplies its own.
                                    UUID.fromString(shellEnv[2])

                                    assertTrue(
                                        interactiveStdoutCaptured.await().contains("STDIN_ECHO:remote-ping"),
                                    )

                                    val offlineExecFailure = assertIs<StableSpawnTerminalResult.Failure>(
                                        cmdCommits.getValue("call-offline-exec").result,
                                    )
                                    assertTrue(offlineExecFailure.message.contains("FAILED_NOT_DISPATCHED"))
                                    assertTrue(offlineExecFailure.message.contains("no side effects occurred"))

                                    val midflight = assertIs<StableSpawnTerminalResult.Output>(
                                        cmdCommits.getValue("call-midflight-drop").result,
                                    ).value
                                    // WS disconnects do not mark tracked terminals Disconnected; await settles on timeout as Running.
                                    assertEquals(TerminalExecutionStatus.Running, midflight.status)
                                    assertTrue(midflight.timedOut)

                                    val patchCommits = commits.filterIsInstance<StablePatch>()
                                        .associateBy { it.callId }
                                    assertIs<StablePatchToolExecutionResult.Success>(
                                        patchCommits.getValue("call-patch-ok").result,
                                    )
                                    val offlinePatchFailure = assertIs<StablePatchToolExecutionResult.Failure>(
                                        patchCommits.getValue("call-offline-patch").result,
                                    )
                                    assertTrue(offlinePatchFailure.reason.contains("FAILED_NOT_DISPATCHED"))

                                    val mediaCommits = commits.filterIsInstance<StableReadMedia>()
                                        .associateBy { it.callId }
                                    val mediaOk = assertIs<StableReadMediaResult.Success>(
                                        mediaCommits.getValue("call-media-ok").result,
                                    )
                                    assertTrue(mediaOk.output.imageUrl.startsWith("data:image/png;base64,"))
                                    val offlineMediaFailure = assertIs<StableReadMediaResult.Failure>(
                                        mediaCommits.getValue("call-offline-media").result,
                                    )
                                    assertTrue(offlineMediaFailure.message.contains("FAILED_NOT_DISPATCHED"))
                                    assertNotNull(mediaOk.output)
                                }
                            } finally {
                                daemon1?.shutdown("cleanup")
                                daemon2?.shutdown("cleanup")
                                exec1?.close()
                                exec2?.close()
                                rpcHttpClient.close()
                            }
                        }
                    }
                    } finally {
                        wakeups.close()
                        turnStore.close()
                        sharedRedis.close()
                    }
                }
            } finally {
                runCatching {
                    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                        adminDb.transaction {
                            exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""")
                        }
                    }
                }
                tempRoot.deleteRecursively()
            }
        }
    }
}

private fun newRemoteToolTrustingClient(certFile: File): HttpClient {
    val cert = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("remote-tool-test-server", cert)
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(trustStore)
    }
    val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    return HttpClient(CIO) {
        followRedirects = false
        install(WebSockets)
        engine {
            https {
                this.trustManager = trustManager
            }
        }
    }
}
