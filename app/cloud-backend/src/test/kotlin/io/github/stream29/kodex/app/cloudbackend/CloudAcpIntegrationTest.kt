package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.backend.PostgresAcpSchema
import io.github.stream29.kodex.acp.backend.PostgresAcpStore
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReason
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentruntime.contract.submitUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpSessionStoppedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentAcpClientProfilesHeader
import io.github.stream29.kodex.env.protocol.EnvironmentAcpBridgeEnvironmentHeader
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame as FrameMessage
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAcpBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as P
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.decodeValue
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readLineStrict
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val acpTestEnv = EnvironmentId("fixture")
private val acpTestModel = OpenAiModelId("acp-fixture-model")

val cloudAcpSqlPolicyTest by testSuite {
    test("ACP SQL admits the advertised table and aggregate subset only") {
        assertTrue(isCloudAcpSelect("SELECT count(*) FROM acp_sessions;"))
        assertTrue(isCloudAcpSelect("SELECT acp_session_id, title FROM acp_sessions WHERE archived = false ORDER BY updated_at DESC"))
        assertTrue(isCloudAcpSelect("SELECT config_id, cached_config_options_json FROM acp_client_configs"))
        assertTrue(isCloudAcpSelect("SELECT commit_index, type FROM acp_session_commits WHERE acp_session_id = 1 ORDER BY commit_index"))
        assertFalse(isCloudAcpSelect("SELECT seq FROM acp_session_commits"))
        assertFalse(isCloudAcpSelect("SELECT * FROM agent_commits"))
        assertFalse(isCloudAcpSelect("SELECT * FROM cloud_settings"))
        assertFalse(isCloudAcpSelect("SELECT * FROM acp_sessions, agent_commits"))
        assertFalse(isCloudAcpSelect("SELECT * FROM acp_sessions; SELECT * FROM agent_commits"))
    }
}

val cloudAcpIntegrationTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null ||
        System.getenv("KODEX_TEST_CLOUD_REDIS_URI") == null
    ) TestConfig.disable() else TestConfig,
) {
    test("P04 projects the same catalog across batches with real PostgreSQL and Redis") {
        verifyBatchedAcpCatalog()
    }

    test("P04 SQL counts and EXPLAIN buffers across catalog and history sizes") {
        verifyAcpCatalogQueryBudget()
    }

    test("ACP profile schema updates preserve sessions, commits, and defaults") {
        withFrontendHttpFixture(listen = false) { fixture ->
            val dataSource = CloudAcpDataSource(fixture.database)
            dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    PostgresAcpSchema.Statements.filterNot {
                        it.startsWith("ALTER TABLE acp_sessions") || it.startsWith("CREATE TABLE IF NOT EXISTS acp_client_configs") ||
                            it.contains("schedule_receipt")
                    }.forEach { statement.execute(it) }
                    statement.executeUpdate(
                        """INSERT INTO acp_configs VALUES ('agy', '{"model":"legacy"}', now())""",
                    )
                    statement.executeUpdate(
                        """INSERT INTO acp_sessions(environment_id, external_session_id, cwd, created_at, updated_at)
                            VALUES ('fixture', 'original', '/legacy', now(), now())""",
                    )
                    statement.executeUpdate(
                        """INSERT INTO acp_session_commits(acp_session_id, commit_index, type, created_at, payload_json)
                            VALUES (1, 0, 'user_message', now(), '{}')""",
                    )
                }
            }
            val store = PostgresAcpStore(dataSource)
            repeat(2) { store.ensureSchema() }
            val legacy = assertNotNull(store.getSession(AcpSessionId(1)))
            assertNull(legacy.clientConfigId)
            assertEquals("original", legacy.externalSessionId)
            assertEquals("/legacy", legacy.cwd)
            assertEquals(AcpEventType.UserMessage, store.readEvents(legacy.sessionId).records.single().type)
            assertEquals(mapOf("model" to "legacy"), store.getConfig(AcpProvider.Agy)?.defaults)
            assertTrue(store.listClientConfigs().isEmpty())
        }
    }

    test("all ACP routes mount; v4 prompt stops wake parked agents and dispatch the existing hooks") {
        withTimeout(45.seconds) {
            withAcpTestFixture { fixture, turns, wakeups, prefix ->
                val sessionToWatch = CompletableDeferred<Int>()
                val resumedPrompt = CompletableDeferred<List<ResponseItem>>()
                val modelCalls = AtomicInteger()
                val bridge = CloudEnvironmentRuntimeBridge(fixture.database.ioDispatcher)
                val hooks = listOf(
                    "completed" to NotificationHookType.StopAssistantMessage,
                    "question" to NotificationHookType.AskUserCreated,
                    "failed" to NotificationHookType.StopUnhandledError,
                ).map { (name, type) -> NotificationHook(name, setOf(type), "fixture-only", acpTestEnv.value) }
                withBackendServicesWithPersistence(
                    home = Path(fixture.root.toString(), "acp-home"),
                    codexHome = Path(fixture.root.toString(), "acp-codex"),
                    agentsHome = Path(fixture.root.toString(), "acp-agents"),
                    defaults = defaultBackendSettings().copy(sessionTitle = SessionTitleSettings(enabled = false), hooks = hooks),
                    turnStore = turns,
                    createClient = {
                        mockOpenAiClient {
                            listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                            createResponse { request ->
                                if (modelCalls.incrementAndGet() in setOf(1, 3)) {
                                    val id = sessionToWatch.await()
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0, ResponseItem.FunctionCall(
                                                name = "await_event", callId = "acp-await",
                                                arguments = """{"name":"Watch ACP","events":[{"type":"acp_session_stopped","acp_session_id":$id}]}""",
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "park", endTurn = false)),
                                    )
                                } else {
                                    resumedPrompt.complete(request.input)
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0, ResponseItem.Message(
                                                role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("Done.")),
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)),
                                    )
                                }
                            }
                        }
                    },
                    openOAuthListener = { _, _, _ -> error("Unused in ACP fixture") },
                    createPersistence = { owner, dependencies, admission ->
                        createPostgresBackendPersistence(
                            owner, fixture.database, dependencies, admission, environmentBridge = bridge,
                        )
                    },
                ) { services ->
                    withCloudBackendServer(
                        CloudBackendServerConfig(
                            port = 0, insecureHttp = true, commandAdmissionNamespace = fixture.admissionNamespace, turnKeyPrefix = prefix,
                        ),
                        fixture.database, fixture.tokens, services, CloudOAuthCallbackHub(), { true },
                        environmentBridge = bridge, sharedRedis = fixture.redis,
                        turnStore = turns, turnWakeupSource = wakeups.asTurnWakeupSource(),
                    ) { cloud ->
                        val url = "http://127.0.0.1:${cloud.boundPort}"
                        val operator = fixture.operator.plaintextToken
                        val environment = fixture.environment.plaintextToken
                        val peer = AcpTestPeer()
                        HttpClient(CIO) { install(WebSockets) }.use { http ->
                            val socket = launch { peer.connect(http, url, environment, cloud) }
                            try {
                                peer.connected.await()
                                cloud.environmentHub.environments.first { it.any { env -> env.capabilities.agyAcp } }
                                val repo = services.sessionRepository
                                val agentId = repo.create(acpTestEnv.value)
                                val agent = repo.open(agentId)
                                agent.runtime.modify { it.initialize(KodexAgentSettings(acpTestModel, cwd = fixture.root.toString())) }
                                val cli = cloud.environmentHub.agentCliRegistry.issue(AgentCliHostKey(
                                    agentId, agent.runtime.invocationId, acpTestEnv, peer.connected.await().connectionGeneration,
                                )).plaintextToken
                                val cookie = fixture.tokens.createBrowserSession(fixture.operator.record.tokenId, 60)
                                verifyAcpRouteAuth(http, url, operator, cli, environment, cookie)

                                withBearerBusinessHttpClient(url, operator, { config -> HttpClient(CIO) { config(this) } }) {
                                    val acp = httpAcpBusiness(it)
                                    val beforeSpawn = acp.streamCatalogNonce().first()
                                    val session = acp.spawnSession(cwd = "/work")
                                    val mainBridge = peer.defaultOpens.receive()
                                    val acpCli = mainBridge.scopedToken(url, session.sessionId)
                                    assertEquals(
                                        AcpCliHostKey(session.sessionId, mainBridge.bridgeId, acpTestEnv, mainBridge.generation),
                                        cloud.environmentHub.acpCliRegistry.verify(acpCli)?.hostKey,
                                    )
                                    assertTrue(acp.streamCatalogNonce().first() > beforeSpawn)
                                    assertEquals("ACP fixture", session.environmentName)
                                    sessionToWatch.complete(session.sessionId.value)
                                    assertIs<AcpSessionStreamEvent.Snapshot>(acp.streamSession(session.sessionId).first())
                                    val stored = acp.queryAcpSql("SELECT title FROM acp_sessions")
                                    assertNull(stored.error)
                                    assertEquals("work", stored.rows?.single()?.single()?.jsonPrimitive?.content)
                                    assertEquals(AgentSqlError.DENIED, acp.queryAcpSql("SELECT * FROM agent_commits").error?.code)
                                    val secondAcp = withBearerBusinessHttpClient(url, cli, { config -> HttpClient(CIO) { config(this) } }) { cliHttp ->
                                        val bound = httpAcpBusiness(cliHttp).spawnSession(cwd = "/agent-bound")
                                        assertEquals(session.environmentName, bound.environmentName)
                                        bound
                                    }
                                    val secondBridge = peer.defaultOpens.receive()
                                    val secondToken = secondBridge.scopedToken(url, secondAcp.sessionId)
                                    assertTrue(secondToken != acpCli)
                                    verifyAcpCliBusinessAuth(
                                        it, url, acpCli, secondToken, cli, session.sessionId, secondAcp.sessionId, agentId,
                                    )
                                    assertEquals(403, http.get("$url/api/v1/auth/session") { bearerAuth(acpCli) }.status.value)
                                    assertNull(session.clientConfigId)

                                    val args = listOf("--acp", "two words")
                                    val profile = acp.upsertClientConfig(
                                        id = "fixture-custom", name = "Custom", environmentId = acpTestEnv.value,
                                        command = "/opt/custom-acp", args = args, defaults = mapOf("model" to "fast"),
                                    )
                                    assertTrue(profile.online)
                                    assertEquals("ACP fixture", profile.environmentName)
                                    assertEquals(profile, acp.listClientConfigs().single())
                                    val probed = acp.probeClientConfigOptions(profile.id, cwd = "/probe")
                                    val probeBridge = peer.profileOpens.receive()
                                    assertTrue(probeBridge.environment.isEmpty(), "ACP config probes must not receive a credential")
                                    assertEquals(profile.command, probeBridge.command)
                                    assertEquals(args, probeBridge.args)
                                    assertEquals(probeBridge.bridgeId to "/probe", peer.profileDirectories.receive())
                                    assertEquals(probeBridge.bridgeId, peer.profileSessionCloses.receive())
                                    assertEquals(probeBridge.bridgeId, peer.profileBridgeCloses.receive())
                                    assertEquals(listOf("fast", "quality"), probed.cachedConfigOptions.single().options.map { it.value })
                                    assertEquals(2, acp.listSessions().size)

                                    val edited = acp.upsertClientConfig(
                                        profile.id, "Renamed", acpTestEnv.value, profile.command, args, profile.defaults,
                                    )
                                    assertEquals(probed.cachedConfigOptions, edited.cachedConfigOptions)
                                    val profiled = acp.spawnSession(
                                        cwd = "/profiled", clientConfigId = profile.id, configOverrides = mapOf("model" to "quality"),
                                    )
                                    val sessionBridge = peer.profileOpens.receive()
                                    val profileToken = sessionBridge.scopedToken(url, profiled.sessionId)
                                    assertTrue(sessionBridge.bridgeId != probeBridge.bridgeId)
                                    assertEquals(profile.command, sessionBridge.command)
                                    assertEquals(sessionBridge.bridgeId to "/profiled", peer.profileDirectories.receive())
                                    assertEquals(profile.id, profiled.clientConfigId)
                                    assertEquals(profile.id, acp.getSession(profiled.sessionId).clientConfigId)
                                    assertEquals("quality", profiled.configOptions.single().currentValue)
                                    assertEquals("quality", acp.listClientConfigs().single().cachedConfigOptions.single().currentValue)

                                    val second = acp.upsertClientConfig(
                                        name = "Second", environmentId = acpTestEnv.value, command = "/opt/other-acp",
                                    )
                                    val other = acp.spawnSession(cwd = "/second", clientConfigId = second.id)
                                    val otherBridge = peer.profileOpens.receive()
                                    assertTrue(otherBridge.bridgeId != sessionBridge.bridgeId)
                                    assertEquals(second.command, otherBridge.command)
                                    assertEquals(otherBridge.bridgeId to "/second", peer.profileDirectories.receive())
                                    assertEquals(
                                        listOf(profile.id, second.id).sorted(),
                                        acp.queryAcpSql("SELECT config_id FROM acp_client_configs ORDER BY config_id").rows
                                            ?.map { row -> row.single().jsonPrimitive.content }?.sorted(),
                                    )
                                    // Both fixture processes return the same external session ID.
                                    assertEquals(second.id, acp.getSession(other.sessionId).clientConfigId)
                                    assertTrue(acp.deleteClientConfig(profile.id))
                                    assertFalse(acp.deleteClientConfig(profile.id))
                                    assertEquals(profile.id, acp.getSession(profiled.sessionId).clientConfigId)
                                    assertTrue(acp.deleteSession(profiled.sessionId))
                                    assertAcpCliRevoked(url, profileToken)
                                    assertEquals(sessionBridge.bridgeId, peer.profileBridgeCloses.receive())
                                    assertIs<AcpSessionStateValue.Idle>(acp.getSession(other.sessionId).state)
                                    acp.keepSessionAlive(session.sessionId)

                                    val prompt = listOf(AcpPromptPart.Text("héllo".repeat(90)))
                                    val submit = acp.submitPrompt(session.sessionId, prompt)
                                    val running = assertIs<AcpSessionStateValue.Running>(submit.state)
                                    peer.prompts.receive()
                                    val userTypes = setOf(AcpCommitType.UserMessage)
                                    assertEquals(1, acp.countCommitsIn(session.sessionId, 0, 0, userTypes))
                                    val first = acp.queryCommits(session.sessionId, 0, 0, userTypes, AcpCommitDirection.Desc, 1)
                                    assertEquals(0, first.records.single().commitIndex)
                                    withBearerBusinessHttpClient(url, acpCli, { config -> HttpClient(CIO) { config(this) } }) { cliHttp ->
                                        val scoped = httpAcpBusiness(cliHttp)
                                        val ask = scoped.createAcpAskUser(
                                            session.sessionId,
                                            AcpAskUserArgs(listOf(AcpAskUserQuestion("q", "Choice", "Proceed?"))),
                                            waitForAnswer = true,
                                        )
                                        assertEquals(ask, acp.getSession(session.sessionId).pendingAsk)
                                        val created = peer.nextAcpHook<Notification.AcpAskUserCreated>()
                                        assertEquals("question", created.first)
                                        assertEquals(ask, created.second.entry)
                                        val stillRunning = cliHttp.snapshots(
                                            G.awaitEvents, Unit, AwaitEventsRequest(listOf(
                                                CliAwaitEventInput.AcpSessionStopped(session.sessionId.value, running.turnId),
                                                CliAwaitEventInput.Timeout(25),
                                            )),
                                        ).first()
                                        assertTrue(stillRunning.timedOut, "An ACP CLI wait for an answer does not stop the turn")
                                        val answer = AcpAskUserAnswer(mapOf("q" to AcpAskUserQuestionAnswer(listOf("Yes"))))
                                        val waiting = async { scoped.awaitAcpAskUserAnswer(session.sessionId, ask.askId) }
                                        assertEquals(answer, acp.submitAcpAskUserAnswer(session.sessionId, ask.askId, answer).answer)
                                        assertEquals(answer, waiting.await())
                                        assertNull(acp.getSession(session.sessionId).pendingAsk)
                                    }
                                    agent.runtime.submitUserMessage(listOf(ContentItem.InputText("Watch ACP.")))
                                    agent.runtime.runningTurn.value?.join()
                                    val pending = assertIs<KodexAgentStateValue.ToolPending>(agent.runtime.state.value)
                                    assertEquals(mapOf(session.sessionId.value to running.turnId), assertIs<PendingAwait>(pending.events.single()).acpTargets)
                                    repo.closeSession(agentId)
                                    peer.replies.send("completed")
                                    var textKey: String? = null
                                    while (textKey == null) {
                                        textKey = (acp.getSession(session.sessionId).state as? AcpSessionStateValue.Running)?.activeTextKey
                                        if (textKey == null) delay(10L)
                                    }
                                    assertEquals(listOf("réponse"), acp.followText(textKey).onEach {
                                        peer.finishLiveText.send(Unit)
                                    }.toList())
                                    assertTrue(acp.followText(textKey).toList().isEmpty())
                                    val hook = peer.nextAcpHook<Notification.AcpSessionStopped>()
                                    assertEquals("completed", hook.first)
                                    assertEquals(
                                        Notification.AcpSessionStopped.Outcome.TurnCompleted("end_turn", "réponse"),
                                        hook.second.outcome,
                                    )
                                    val observed = it.snapshots(
                                        G.awaitEvents, Unit, AwaitEventsRequest(listOf(
                                            CliAwaitEventInput.AcpSessionStopped(session.sessionId.value, running.turnId),
                                            CliAwaitEventInput.Timeout(2_000),
                                        )),
                                    ).first()
                                    val stopped = assertIs<AwaitTriggeredEvent.AcpSessionStopped>(observed.triggered.single())
                                    assertEquals(running.turnId, stopped.turnId)
                                    assertEquals("end_turn", stopped.stopReason)
                                    assertEquals(1, acp.countCommitsIn(
                                        session.sessionId, stopped.latestSeq, stopped.latestSeq, setOf(AcpCommitType.TurnFinished),
                                    ))
                                    val context = resumedPrompt.await().filterIsInstance<ResponseItem.Message>()
                                        .flatMap { message -> message.content }.filterIsInstance<ContentItem.InputText>()
                                    assertTrue(context.any { it.text.contains("ACP session #${session.sessionId.value}") && it.text.contains("réponse") })
                                    val reopened = assertNotNull(repo.openSessions.value[agentId])
                                    reopened.runtime.runningTurn.value?.join()
                                    val commits = reopened.storage.getCommitsIn(
                                        0..reopened.storage.latestIndex(),
                                        setOf(AgentCommitType.ToolAwaitEvent, AgentCommitType.EventAcpSessionStopped),
                                    ).map { record -> record.commit }
                                    assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(commits.first()).result)
                                    assertEquals(running.turnId, assertIs<StableAcpSessionStoppedEvent>(commits.last()).turnId)

                                    val lateAgent = repo.open(repo.create(acpTestEnv.value))
                                    lateAgent.runtime.modify { it.initialize(KodexAgentSettings(acpTestModel, cwd = fixture.root.toString())) }
                                    lateAgent.runtime.submitUserMessage(listOf(ContentItem.InputText("Check the already stopped ACP turn.")))
                                    lateAgent.runtime.runningTurn.value?.join()
                                    val lateAwait = lateAgent.storage.getCommitsIn(
                                        0..lateAgent.storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent),
                                    ).single().commit
                                    assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(lateAwait).result)

                                    acp.submitPrompt(session.sessionId, prompt)
                                    peer.prompts.receive()
                                    peer.replies.send("question")
                                    val nativeHook = peer.nextAcpHook<Notification.AcpAskUserCreated>()
                                    assertEquals("question", nativeHook.first)
                                    assertEquals("Continue?", nativeHook.second.entry.arguments.questions.single().question)
                                    val nativeAsk = assertNotNull(acp.getSession(session.sessionId).pendingAsk)
                                    assertEquals(AcpAskUserSource.AcpNative, nativeAsk.source)
                                    assertEquals(0, acp.countCommitsIn(session.sessionId, 0, Int.MAX_VALUE, setOf(AcpCommitType.ToolCall)))
                                    val questionId = nativeAsk.arguments.questions.single().id
                                    acp.submitAcpAskUserAnswer(session.sessionId, nativeAsk.askId,
                                        AcpAskUserAnswer(mapOf(questionId to AcpAskUserQuestionAnswer(listOf("Continue")))),
                                    )
                                    peer.prompts.receive() // Answer resumes via session/prompt; no extra composer message.
                                    peer.replies.send("failed")
                                    val failed = peer.nextAcpHook<Notification.AcpSessionStopped>()
                                    assertEquals("failed", failed.first)
                                    assertIs<Notification.AcpSessionStopped.Outcome.TurnFailed>(failed.second.outcome)
                                    verifyStopAndSubmitViaHttp(acp, peer, secondAcp.sessionId)
                                    peer.exitBridges.send(secondBridge)
                                    while (cloud.environmentHub.acpCliRegistry.verify(secondToken) != null) delay(10)
                                    assertAcpCliRevoked(url, secondToken)
                                    val otherToken = otherBridge.scopedToken(url, other.sessionId)
                                    assertNotNull(cloud.environmentHub.acpCliRegistry.verify(otherToken))
                                    checkNotNull(cloud.environmentHub.acpSessions).detachSession(other.sessionId)
                                    assertAcpCliRevoked(url, otherToken)
                                    socket.cancelAndJoin()
                                    while (acp.getSession(session.sessionId).online) delay(10)
                                    assertAcpCliRevoked(url, acpCli)
                                    assertIs<AcpSessionStateValue.Detached>(acp.getSession(session.sessionId).state)
                                    assertFalse(acp.listClientConfigs().single().online)
                                }
                            } finally {
                                socket.cancelAndJoin()
                            }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun verifyStopAndSubmitViaHttp(acp: AcpBusiness, peer: AcpTestPeer, sid: AcpSessionId) {
    val old = listOf(AcpPromptPart.Text("original"))
    val replacement = listOf(AcpPromptPart.Text("replacement"))
    assertNull(acp.getLatestHandoff(sid))
    val original = acp.submitPrompt(sid, old, "start")
    assertEquals(AcpSubmitDisposition.Direct, original.disposition)
    peer.prompts.receive()
    val started = assertNotNull(acp.getSubmitReceipt(sid, "start"))
    assertEquals(AcpSubmitStatus.Started, started.status)
    // A client that lost the original response must not cancel the turn it just started.
    assertEquals(started, acp.submitPrompt(sid, old, "start"))
    assertNull(peer.cancels.tryReceive().getOrNull())
    val handoff = acp.submitPrompt(sid, replacement, "replace")
    assertEquals(AcpSubmitStatus.WaitingOld, handoff.status)
    assertEquals(handoff, acp.getLatestHandoff(sid))
    peer.cancels.receive()
    assertEquals(handoff, acp.submitPrompt(sid, replacement, "replace"))
    val conflict = acp.submitPrompt(sid, old, "second")
    assertEquals(AcpSubmitReason.Conflict, conflict.reason)
    assertEquals(0, acp.getSession(sid).pendingInputCount)
    assertNull(withTimeoutOrNull(75L) { peer.prompts.receive() })
    assertNull(peer.cancels.tryReceive().getOrNull())
    peer.replies.send("cancelled")
    peer.prompts.receive()
    val next = assertNotNull(acp.getSubmitReceipt(sid, "replace"))
    assertEquals(AcpSubmitStatus.Started, next.status)
    assertNotNull(next.turnId)
    assertTrue(started.turnId != next.turnId)
    assertEquals(conflict, acp.submitPrompt(sid, old, "second"))
    assertEquals(next, acp.getLatestHandoff(sid))
    peer.replies.send("cancelled")
}

private fun FrameMessage.AcpBridgeOpen.scopedToken(url: String, sessionId: AcpSessionId): String {
    assertEquals(sessionId.value.toString(), environment["KODEX_ACP_SESSION_ID"])
    assertEquals(url, environment["KODEX_BACKEND_URL"])
    return assertNotNull(environment["KODEX_BACKEND_TOKEN"]).also {
        assertTrue(it.startsWith(AcpCliTokenPrefix))
        assertFalse(toString().contains(it))
    }
}

private suspend fun verifyAcpCliBusinessAuth(
    operator: BusinessHttpClient, url: String, bearer: String, otherBearer: String,
    agentBearer: String, own: AcpSessionId, other: AcpSessionId, agentId: AgentId,
) {
    withBearerBusinessHttpClient(url, bearer, { config -> HttpClient(CIO) { config(this) } }) { http ->
        assertTrue(http.unary(G.getEnvironments, Unit, Unit).any { it.environmentId == acpTestEnv })
        http.unary(G.listMcpTools, Unit, Unit)
        assertTrue(http.unary(G.listEnvironmentTerminals, Unit, BusinessRequests.EnvironmentTerminalList()).isEmpty())
        assertEquals(own, httpAcpBusiness(http).getSession(own).sessionId)
        assertEquals(operator.unary(G.listDeviceTokens, Unit, Unit), http.unary(G.listDeviceTokens, Unit, Unit))
        assertEquals(operator.unary(G.getSettings, Unit, Unit), http.unary(G.getSettings, Unit, Unit))
        assertEquals(operator.unary(G.getModels, Unit, Unit), http.unary(G.getModels, Unit, Unit))
        assertEquals(operator.unary(P.listClientConfigs, Unit, Unit), http.unary(P.listClientConfigs, Unit, Unit))
        assertEquals(operator.unary(G.getAgentSqlSchema, Unit, Unit), http.unary(G.getAgentSqlSchema, Unit, Unit))
        val connect = http.unary(G.createEnvironmentConnectCommand, Unit, EnvironmentConnectRequest("acp-cli-fixture"))
        assertEquals("acp-cli-fixture", connect.displayName)
        val agent = BusinessParameters.Agent(agentId)
        assertEquals(operator.unary(A.getState, agent, Unit), http.unary(A.getState, agent, Unit))
        assertEquals(operator.unary(G.listSchedules, agent, Unit), http.unary(G.listSchedules, agent, Unit))

        val ownPath = BusinessParameters.AcpSession(own)
        val otherPath = BusinessParameters.AcpSession(other)
        val range = BusinessRequests.CountAcpCommits(0, Int.MAX_VALUE, AcpCommitType.IndexTypes)
        assertEquals(0, http.unary(P.countCommitsIn, ownPath, range))
        assertEquals(operator.unary(P.countCommitsIn, otherPath, range), http.unary(P.countCommitsIn, otherPath, range))
        val create = BusinessRequests.CreateSchedule(ScheduleTriggerSpec.DelaySeconds(3600), "test credential")
        val created = http.unary(G.createAcpSessionSchedule, ownPath, create)
        assertEquals(ScheduleTarget.AcpSession(own), created.target)
        // Creation returns the input instants; PostgreSQL stores them at microsecond precision.
        val schedule = http.unary(G.listAcpSessionSchedules, ownPath, Unit).single()
        assertEquals(created.scheduleId, schedule.scheduleId)
        assertEquals(created.target, schedule.target)
        assertEquals(created.description, schedule.description)
        val entry = operator.unary(G.listAllSchedules, Unit, Unit).single { it.record.scheduleId == schedule.scheduleId }
        assertEquals(schedule, entry.record)
        assertNull(entry.rootAgentId)
        assertEquals("work", entry.sessionName)
        assertEquals("/work", entry.cwd)
        assertEquals(acpTestEnv.value, entry.environmentId)
        assertTrue(http.unary(G.listAllSchedules, Unit, Unit).any { it == entry })
        coroutineScope {
            val name = "renamed ACP schedule session"
            val initialSnapshot = CompletableDeferred<Unit>()
            val renamed = async {
                operator.snapshots(G.getSchedulesFlow, Unit, Unit)
                    .onEach { initialSnapshot.complete(Unit) }
                    .first { snapshot -> snapshot.any { it.record == schedule && it.sessionName == name } }
            }
            initialSnapshot.await()
            val acp = httpAcpBusiness(operator)
            assertEquals(name, acp.renameSession(own, name).title)
            renamed.await()
            acp.renameSession(own, "work")
        }
        assertTrue(http.unary(G.listAcpSessionSchedules, otherPath, Unit).isEmpty())
        val crossTarget = http.unary(G.createAcpSessionSchedule, otherPath, create)
        assertEquals(ScheduleTarget.AcpSession(other), crossTarget.target)
        assertTrue(http.unary(G.deleteSchedule, Unit, BusinessRequests.DeleteSchedule(crossTarget.scheduleId)))
        val edit = BusinessRequests.UpdateSchedule(schedule.scheduleId, description = "edited by ACP")
        val updated = withBearerBusinessHttpClient(url, otherBearer, { config -> HttpClient(CIO) { config(this) } }) {
            it.unary(G.updateSchedule, Unit, edit)
        }
        assertEquals(schedule.copy(description = "edited by ACP"), updated)
        assertEquals(updated, http.unary(G.listAcpSessionSchedules, ownPath, Unit).single())
        val delete = BusinessRequests.DeleteSchedule(schedule.scheduleId)
        withBearerBusinessHttpClient(url, agentBearer, { config -> HttpClient(CIO) { config(this) } }) {
            assertTrue(it.unary(G.deleteSchedule, Unit, delete))
        }
        assertTrue(operator.unary(G.listAllSchedules, Unit, Unit).none { it.record.scheduleId == schedule.scheduleId })
    }
}

private suspend fun assertAcpCliRevoked(url: String, bearer: String) {
    withBearerBusinessHttpClient(url, bearer, { config -> HttpClient(CIO) { config(this) } }) { http ->
        assertAcpCliError(BusinessErrorCode.UNAUTHENTICATED) { http.unary(G.getEnvironments, Unit, Unit) }
    }
}

private inline fun assertAcpCliError(code: BusinessErrorCode, call: () -> Unit) {
    val failure = assertFailsWith<BusinessCallException> { call() }
    assertEquals(code, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
}

internal suspend fun withAcpTestFixture(
    block: suspend (FrontendHttpFixture, TurnStore, RedisTurnWakeups, String) -> Unit,
) = withFrontendHttpFixture(listen = false) { fixture ->
    val prefix = "acp-integration:${fixture.admissionNamespace}"
    RedisTurnStore(client = fixture.redis, keyPrefix = prefix, wakeupStreamKey = "$prefix:wakeups").use { turns ->
        RedisTurnWakeups(sharedClient = fixture.redis, streamKey = "$prefix:wakeups").use { wakeups ->
            block(fixture, turns, wakeups, prefix)
        }
    }
}

private suspend fun verifyAcpRouteAuth(
    http: HttpClient, url: String, operator: String, agentCli: String, environment: String, cookie: String,
) {
    val missing = BusinessErrorCode.SESSION_NOT_FOUND
    val bodies = mapOf(
        "P03" to """{"provider":"agy","defaults":{}}""", "P04" to "{}",
        "P05" to """{"cwd":"/work","environmentName":"not-connected"}""", "P07" to "{}",
        "P09" to """{"parts":[{"type":"text","text":"test"}]}""",
        "P11" to """{"configId":"model","value":"default"}""", "P12" to """{"title":"renamed"}""",
        "P13" to """{"archived":true}""", "P15" to """{"sql":"SELECT * FROM acp_sessions"}""",
        "P18" to """{"name":"","environmentId":"fixture","command":"acp-example"}""",
        "P19" to """{"id":"does-not-exist"}""", "P20" to """{"id":"does-not-exist"}""",
        "P24" to """{"arguments":{"questions":[{"id":"q","header":"Choice","question":"Proceed?"}]}}""",
        "P25" to """{"answers":{"answers":{"q":{"answers":["Yes"]}}}}""",
        "P27" to """{"fromInclusive":0,"toInclusive":0,"types":["user_message"]}""",
        "P28" to """{"fromInclusive":0,"toInclusive":0,"types":["user_message"],"direction":"Desc","limit":1}""",
        "P29" to """{"parts":[{"type":"text","text":"test"}],"commandId":"command-1"}""",
    )
    for (route in P.all) {
        val sql = route == P.queryAcpSql || route == P.getAcpSqlSchema
        val expected = when (route.id) {
            "P05" -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
            "P06", "P07", "P08", "P09", "P10", "P11", "P12", "P13", "P14", "P23",
            "P24", "P25", "P26", "P27", "P28", "P29", "P30", "P31" -> missing
            "P18", "P20" -> BusinessErrorCode.INVALID_REQUEST
            else -> null
        }
        val method = if (route.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
        val path = route.pathTemplate.replace("{acpSessionId}", "99999")
            .replace("{askId}", "0")
            .replace("{commandId}", "command-1")
            .replace("{textKey}", "AAAAAAAAAAAAAAAAAAAAAA") + if (route == P.streamSession) "?afterSeq=-1" else ""
        for ((role, bearer) in listOf("operator" to operator, "cookie" to null, "cli" to agentCli, "environment" to environment)) {
            val error = when {
                role == "environment" -> BusinessErrorCode.FORBIDDEN
                role == "cookie" && sql -> BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER
                else -> expected
            }
            http.prepareRequest(url + path) {
                this.method = method
                if (bearer != null) bearerAuth(bearer) else {
                    header(HttpHeaders.Cookie, "$CloudSessionCookieName=$cookie")
                    header(HttpHeaders.Origin, url)
                    header(BusinessCsrfHeader, BackendBusinessProtocol)
                }
                header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
                bodies[route.id]?.let {
                    contentType(ContentType.Application.Json)
                    setBody(it)
                }
            }.execute { response ->
                if (route == P.streamCatalogNonce && error == null) {
                    assertEquals(200, response.status.value, "${route.id} / $role")
                    assertEquals("event: snapshot", response.bodyAsChannel().readLineStrict())
                } else {
                    val payload = response.bodyAsText()
                    if (error == null) {
                        assertEquals(200, response.status.value, "${route.id} / $role: $payload")
                        if (route == P.queryAcpSql) assertNull(P.queryAcpSql.decodeValue(payload.encodeToByteArray()).error)
                    } else {
                        assertEquals(error.status, response.status.value, "${route.id} / $role: $payload")
                        assertEquals(error, BusinessJson.decode(BusinessError.serializer(), payload).code, "${route.id} / $role")
                    }
                }
            }
        }
    }
}

private class AcpTestPeer {
    val connected = CompletableDeferred<FrameMessage.BackendWelcome>()
    val prompts = Channel<Unit>(1)
    val cancels = Channel<Unit>(1)
    val replies = Channel<String>(1)
    val finishLiveText = Channel<Unit>(1)
    val defaultOpens = Channel<FrameMessage.AcpBridgeOpen>(8)
    val exitBridges = Channel<FrameMessage.AcpBridgeOpen>(1)
    val profileOpens = Channel<FrameMessage.AcpBridgeOpen>(8)
    val profileDirectories = Channel<Pair<String, String>>(8)
    val profileSessionCloses = Channel<String>(8)
    val profileBridgeCloses = Channel<String>(8)
    private val hooks = Channel<EnvironmentOperation.InvokeEnvironmentHook>(16)

    suspend inline fun <reified N : Notification> nextAcpHook(): Pair<String, N> {
        while (true) {
            val hook = hooks.receive()
            val notification = Json.decodeFromString(Notification.serializer(), hook.payloadJson)
            if (notification is N) return hook.hookName to notification
        }
    }

    suspend fun connect(http: HttpClient, url: String, bearer: String, cloud: CloudBackendHandle) {
        http.webSocket(urlString = "ws://${url.substringAfter("://")}$AgentConnectWebSocketPath", request = {
            bearerAuth(bearer)
            header(EnvironmentAcpClientProfilesHeader, "1")
            header(EnvironmentAcpBridgeEnvironmentHeader, "1")
        }) {
            suspend fun send(frame: FrameMessage) {
                outgoing.send(Frame.Text(EnvironmentControlJson.encodeToString(FrameMessage.serializer(), frame)))
            }
            val exits = launch {
                for (bridge in exitBridges) {
                    send(FrameMessage.AcpBridgeStatePush(bridge.generation, bridge.bridgeId, AcpBridgeState.Exited(0)))
                }
            }
            send(FrameMessage.AgentHello(
                EnvironmentControlProtocolVersion, cloud.backendInstanceId, acpTestEnv, "ACP fixture", OsPlatform.Linux,
                "acp-test", EnvironmentCapabilities(maxFrameBytes = 256, agyAcp = true),
            ))
            val decoders = mutableMapOf<String, AcpStreamLineDecoder>()
            val profileBridges = mutableSetOf<String>()
            fun profileOptions(value: String) =
                """[{"id":"model","name":"Model","type":"select","currentValue":"$value","options":[{"value":"fast","name":"Fast"},{"value":"quality","name":"Quality"}]}]"""
            for (incomingFrame in incoming) {
                if (incomingFrame !is Frame.Text) continue
                val raw = incomingFrame.readText()
                when (val frame = EnvironmentControlJson.decodeFromString(FrameMessage.serializer(), raw)) {
                    is FrameMessage.BackendWelcome -> connected.complete(frame)
                    is FrameMessage.AcpBridgeOpen -> {
                        decoders[frame.bridgeId] = AcpStreamLineDecoder()
                        if (frame.command != null) {
                            profileBridges += frame.bridgeId
                            profileOpens.send(frame)
                        } else {
                            defaultOpens.send(frame)
                        }
                        send(FrameMessage.AcpBridgeStatePush(frame.generation, frame.bridgeId, AcpBridgeState.Ready))
                    }
                    is FrameMessage.AcpBridgeClose -> {
                        decoders.remove(frame.bridgeId)
                        if (profileBridges.remove(frame.bridgeId)) profileBridgeCloses.send(frame.bridgeId)
                    }
                    is FrameMessage.AcpStreamChunk -> {
                        val decoder = decoders.getValue(frame.bridgeId)
                        assertTrue(raw.encodeToByteArray().size <= 256)
                        // Split every reply, including across the UTF-8 bytes of the assistant text.
                        suspend fun reply(line: String) {
                            for (part in ("$line\n").encodeToByteArray().asList().chunked(17)) {
                                send(frame.copy(dataBase64 = Base64.getEncoder().encodeToString(part.toByteArray())))
                            }
                        }
                        for (line in decoder.feed(Base64.getDecoder().decode(frame.dataBase64))) {
                            val request = Json.parseToJsonElement(line).jsonObject
                            val method = request.getValue("method").jsonPrimitive.content
                            if (method == "session/cancel") {
                                cancels.send(Unit)
                                continue
                            }
                            val id = request["id"] ?: continue
                            val result = when (method) {
                                "initialize" -> """{"protocolVersion":1}"""
                                "session/new" -> {
                                    val cwd = request.getValue("params").jsonObject.getValue("cwd").jsonPrimitive.content
                                    if (frame.bridgeId in profileBridges) {
                                        profileDirectories.send(frame.bridgeId to cwd)
                                        """{"sessionId":"test-session","configOptions":${profileOptions("fast")}}"""
                                    } else {
                                        val session = if (cwd == "/work") "test-session" else "test-session-cli"
                                        """{"sessionId":"$session","configOptions":[]}"""
                                    }
                                }
                                "session/set_config_option" -> {
                                    val value = request.getValue("params").jsonObject.getValue("value").jsonPrimitive.content
                                    """{"configOptions":${profileOptions(value)}}"""
                                }
                                "session/close" -> {
                                    if (frame.bridgeId in profileBridges) profileSessionCloses.send(frame.bridgeId)
                                    "{}"
                                }
                                "session/prompt" -> {
                                    // The same socket must keep serving the built-in agent's context scan.
                                    launch {
                                        prompts.send(Unit)
                                        val outcome = replies.receive()
                                        when (outcome) {
                                            "completed" -> {
                                                reply("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"test-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"réponse"}}}}""")
                                                finishLiveText.receive()
                                            }
                                            "question" -> reply("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"test-session","update":{"sessionUpdate":"tool_call","toolCallId":"question","name":"ask_question","status":"pending","args":{"questions":[{"question":"Continue?"}]}}}}""")
                                            "failed" -> {
                                                reply("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"fixture failure"}}""")
                                                return@launch
                                            }
                                        }
                                        val stopReason = if (outcome == "cancelled") "cancelled" else "end_turn"
                                        reply("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"$stopReason"}}""")
                                    }
                                    continue
                                }
                                else -> "{}"
                            }
                            reply("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                        }
                    }
                    is FrameMessage.DispatchCall -> {
                        val result = when (val operation = frame.operation) {
                            is EnvironmentOperation.InvokeEnvironmentHook -> {
                                hooks.send(operation)
                                EnvironmentOperationResult.HookInvoked(0)
                            }
                            is EnvironmentOperation.ScanEnvironmentContext ->
                                EnvironmentOperationResult.EnvironmentContextScanned(operation.workingDirectory, emptyList())
                            else -> error("Unexpected daemon operation ${operation::class.simpleName}")
                        }
                        send(FrameMessage.CallResult(frame.callId, frame.generation, EnvironmentCallOutcome.Succeeded(result)))
                    }
                    is FrameMessage.Heartbeat -> send(frame)
                    else -> Unit
                }
            }
            exits.cancel()
        }
    }
}
