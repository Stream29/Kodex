package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionOption
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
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
import io.github.stream29.kodex.backend.http.BusinessEffect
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
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
private const val acpTestMainCommand = "/opt/main-acp"

val cloudAcpSqlPolicyTest by testSuite {
    test("ACP SQL admits the advertised table and aggregate subset only") {
        assertTrue(isCloudAcpSelect("SELECT count(*) FROM acp_sessions;"))
        assertTrue(isCloudAcpSelect("SELECT acp_session_id, title FROM acp_sessions WHERE archived = false ORDER BY updated_at DESC"))
        assertTrue(isCloudAcpSelect("SELECT config_id, cached_config_options_json FROM acp_client_configs"))
        assertTrue(isCloudAcpSelect("SELECT commit_index, type FROM acp_session_commits WHERE acp_session_id = 1 ORDER BY commit_index"))
        assertFalse(isCloudAcpSelect("SELECT * FROM acp_configs"))
        assertFalse(isCloudAcpSelect("SELECT client_launch_json FROM acp_sessions"))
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
                                cloud.environmentHub.environments.first {
                                    it.any { env -> env.environmentId == acpTestEnv && env.status == EnvironmentStatus.Online }
                                }
                                val repo = services.sessionRepository
                                val agentId = repo.create(acpTestEnv.value)
                                val agent = repo.open(agentId)
                                agent.runtime.modify { it.initialize(KodexAgentSettings(acpTestModel, cwd = fixture.root.toString())) }
                                val cli = cloud.environmentHub.agentCliRegistry.issue(AgentCliHostKey(
                                    agentId, agent.runtime.invocationId, acpTestEnv, peer.connected.await().connectionGeneration,
                                )).plaintextToken
                                val cookie = fixture.tokens.createBrowserSession(fixture.operator.record.tokenId, 60)
                                verifyAcpRouteAuth(http, url, operator, cli, environment, cookie)
                                verifyClosedAcpSpawnBody(http, url, operator)
                                verifyClosedAcpSpawnBody(http, url, cli)

                                withBearerBusinessHttpClient(url, operator, { config -> HttpClient(CIO) { config(this) } }) {
                                    val acp = httpAcpBusiness(it)
                                    assertTrue(AcpEnvironmentSummary("ACP fixture", online = true) in acp.listEnvironments())
                                    assertTrue(acp.listSessions().isEmpty())
                                    assertNull(peer.opens.tryReceive().getOrNull())
                                    val main = acp.upsertClientConfig(
                                        name = "Main", environmentId = acpTestEnv.value, command = acpTestMainCommand,
                                    )
                                    val beforeSpawn = acp.streamCatalogNonce().first()
                                    val session = acp.spawnSession(main.id, "/work")
                                    val mainBridge = peer.opens.receive()
                                    assertEquals(main.command, mainBridge.command)
                                    assertEquals(mainBridge.bridgeId to "/work", peer.directories.receive())
                                    mainBridge.assertManagedEnvironment(url, session.sessionId)
                                    assertTrue(acp.streamCatalogNonce().first() > beforeSpawn)
                                    assertEquals("ACP fixture", session.environmentName)
                                    assertEquals(main.id, session.clientConfigId)
                                    assertEquals(main.name, session.clientName)
                                    sessionToWatch.complete(session.sessionId.value)
                                    val initialSnapshot = assertIs<AcpSessionStreamEvent.Snapshot>(acp.streamSession(session.sessionId).first())
                                    assertEquals(-1, initialSnapshot.summary.latestSeq)
                                    val streamPath = P.streamSession.pathTemplate.replace("{acpSessionId}", session.sessionId.value.toString())
                                    http.get("$url$streamPath?afterSeq=-1") {
                                        bearerAuth(operator)
                                    }.let { response ->
                                        assertEquals(400, response.status.value)
                                        assertEquals(BusinessErrorCode.INVALID_REQUEST, BusinessJson.decode(BusinessError.serializer(), response.bodyAsText()).code)
                                    }
                                    val stored = acp.queryAcpSql("SELECT title FROM acp_sessions")
                                    assertNull(stored.error)
                                    assertEquals("work", stored.rows?.single()?.single()?.jsonPrimitive?.content)
                                    assertEquals(AgentSqlError.DENIED, acp.queryAcpSql("SELECT * FROM agent_commits").error?.code)
                                    val secondAcp = withBearerBusinessHttpClient(url, cli, { config -> HttpClient(CIO) { config(this) } }) { cliHttp ->
                                        val bound = httpAcpBusiness(cliHttp).spawnSession(main.id, "/agent-bound")
                                        assertEquals(main.id, bound.clientConfigId)
                                        assertEquals(session.environmentName, bound.environmentName)
                                        bound
                                    }
                                    val secondBridge = peer.opens.receive()
                                    assertEquals(main.command, secondBridge.command)
                                    assertEquals(secondBridge.bridgeId to "/agent-bound", peer.directories.receive())
                                    secondBridge.assertManagedEnvironment(url, secondAcp.sessionId)
                                    val localLogin = fixture.tokens.createToken("local ACP CLI login").plaintextToken
                                    verifyAcpBusinessWithLocalLogin(
                                        it, url, localLogin, operator, cli, session.sessionId, secondAcp.sessionId, agentId,
                                    )
                                    for (retired in listOf("kdx_acp_obsolete", "acpcli_obsolete")) {
                                        withBearerBusinessHttpClient(url, retired, { config -> HttpClient(CIO) { config(this) } }) { retiredHttp ->
                                            val failure = assertFailsWith<BusinessCallException> {
                                                retiredHttp.unary(G.getEnvironments, Unit, Unit)
                                            }
                                            assertEquals(BusinessErrorCode.UNAUTHENTICATED,
                                                assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
                                        }
                                    }
                                    val args = listOf("--acp", "two words")
                                    val profile = acp.upsertClientConfig(
                                        id = "fixture-custom", name = "Custom", environmentId = acpTestEnv.value,
                                        command = "/opt/custom-acp", args = args, defaults = mapOf("model" to "fast"),
                                    )
                                    assertTrue(profile.online)
                                    assertEquals("ACP fixture", profile.environmentName)
                                    assertEquals(profile, acp.listClientConfigs().single { it.id == profile.id })
                                    val probed = acp.probeClientConfigOptions(profile.id, cwd = "/probe")
                                    val probeBridge = peer.opens.receive()
                                    assertTrue(probeBridge.environment.isEmpty(), "ACP config probes must not receive a credential")
                                    assertEquals(profile.command, probeBridge.command)
                                    assertEquals(args, probeBridge.args)
                                    assertEquals(probeBridge.bridgeId to "/probe", peer.directories.receive())
                                    assertEquals(probeBridge.bridgeId, peer.sessionCloses.receive())
                                    assertEquals(probeBridge.bridgeId, peer.bridgeCloses.receive())
                                    assertEquals(listOf("fast", "quality"), probed.cachedConfigOptions.single().options.map { it.value })
                                    assertEquals(2, acp.listSessions().size)

                                    val edited = acp.upsertClientConfig(
                                        profile.id, "Renamed", acpTestEnv.value, profile.command, args, mapOf("model" to "fast"),
                                    )
                                    assertEquals(probed.cachedConfigOptions, edited.cachedConfigOptions)
                                    val profiled = acp.spawnSession(
                                        cwd = "/profiled", clientConfigId = profile.id, configOverrides = mapOf("model" to "quality"),
                                    )
                                    val sessionBridge = peer.opens.receive()
                                    sessionBridge.assertManagedEnvironment(url, profiled.sessionId)
                                    assertTrue(sessionBridge.bridgeId != probeBridge.bridgeId)
                                    assertEquals(profile.command, sessionBridge.command)
                                    assertEquals(sessionBridge.bridgeId to "/profiled", peer.directories.receive())
                                    assertEquals(profile.id, profiled.clientConfigId)
                                    assertEquals(edited.name, profiled.clientName)
                                    assertEquals(profile.id, acp.getSession(profiled.sessionId).clientConfigId)
                                    assertEquals("quality", profiled.configOptions.single().currentValue)
                                    assertEquals("quality", acp.listClientConfigs().single { it.id == profile.id }.cachedConfigOptions.single().currentValue)
                                    val renamed = acp.upsertClientConfig(
                                        profile.id, "Renamed Again", acpTestEnv.value, profile.command, args, mapOf("model" to "quality"),
                                    )
                                    assertEquals(renamed.name, acp.getSession(profiled.sessionId).clientName)
                                    assertAcpClientConfigConflict {
                                        acp.upsertClientConfig(profile.id, renamed.name, acpTestEnv.value, "/opt/changed-acp", args, renamed.defaults)
                                    }
                                    assertEquals(renamed, acp.listClientConfigs().single { it.id == profile.id })

                                    val second = acp.upsertClientConfig(
                                        name = "Second", environmentId = acpTestEnv.value, command = "/opt/other-acp",
                                    )
                                    val other = acp.spawnSession(cwd = "/second", clientConfigId = second.id)
                                    val otherBridge = peer.opens.receive()
                                    assertTrue(otherBridge.bridgeId != sessionBridge.bridgeId)
                                    assertEquals(second.command, otherBridge.command)
                                    assertEquals(otherBridge.bridgeId to "/second", peer.directories.receive())
                                    assertEquals(
                                        listOf(main.id, profile.id, second.id).sorted(),
                                        acp.queryAcpSql("SELECT config_id FROM acp_client_configs ORDER BY config_id").rows
                                            ?.map { row -> row.single().jsonPrimitive.content }?.sorted(),
                                    )
                                    // Both fixture processes return the same external session ID.
                                    assertEquals(second.id, acp.getSession(other.sessionId).clientConfigId)
                                    assertAcpClientConfigConflict { acp.deleteClientConfig(profile.id) }
                                    assertTrue(acp.setArchived(profiled.sessionId, true).archived)
                                    assertAcpClientConfigConflict { acp.deleteClientConfig(profile.id) }
                                    assertEquals(profile.id, acp.getSession(profiled.sessionId).clientConfigId)
                                    assertTrue(acp.deleteSession(profiled.sessionId))
                                    assertTrue(acp.deleteClientConfig(profile.id))
                                    assertFalse(acp.deleteClientConfig(profile.id))
                                    assertEquals(sessionBridge.bridgeId, peer.bridgeCloses.receive())
                                    assertIs<AcpSessionStateValue.Idle>(acp.getSession(other.sessionId).state)
                                    acp.keepSessionAlive(session.sessionId)

                                    val prompt = listOf(AcpPromptPart.Text("héllo".repeat(90)))
                                    val turnId = coroutineScope {
                                        val subscribed = CompletableDeferred<Unit>()
                                        val firstCommit = async {
                                            acp.streamSession(session.sessionId).onEach {
                                                if (it is AcpSessionStreamEvent.Snapshot) subscribed.complete(Unit)
                                            }.first { it is AcpSessionStreamEvent.StateChanged && it.latestSeq >= 0 }
                                        }
                                        subscribed.await()
                                        val submit = acp.submitPrompt(session.sessionId, prompt, "first-turn")
                                        assertTrue(submit.accepted)
                                        peer.prompts.receive()
                                        val frame = assertIs<AcpSessionStreamEvent.StateChanged>(firstCommit.await())
                                        assertEquals(0, frame.latestSeq)
                                        assertIs<AcpSessionStateValue.Running>(frame.state).turnId
                                    }
                                    val userTypes = setOf(AcpCommitType.UserMessage)
                                    assertEquals(1, acp.countCommitsIn(session.sessionId, 0, 0, userTypes))
                                    val first = acp.queryCommits(session.sessionId, 0, 0, userTypes, AcpCommitDirection.Desc, 1)
                                    assertEquals(0, first.records.single().commitIndex)
                                    withBearerBusinessHttpClient(url, localLogin, { config -> HttpClient(CIO) { config(this) } }) { cliHttp ->
                                        val local = httpAcpBusiness(cliHttp)
                                        val ask = local.createAcpAskUser(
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
                                                CliAwaitEventInput.AcpSessionStopped(session.sessionId.value, turnId),
                                                CliAwaitEventInput.Timeout(25),
                                            )),
                                        ).first()
                                        assertTrue(stillRunning.timedOut, "An ACP CLI wait for an answer does not stop the turn")
                                        val answer = AcpAskUserAnswer(mapOf("q" to AcpAskUserQuestionAnswer(listOf("Yes"))))
                                        val waiting = async { local.awaitAcpAskUserAnswer(session.sessionId, ask.askId) }
                                        assertEquals(answer, acp.submitAcpAskUserAnswer(session.sessionId, ask.askId, answer).answer)
                                        assertEquals(answer, waiting.await())
                                        assertNull(acp.getSession(session.sessionId).pendingAsk)
                                    }
                                    agent.runtime.submitUserMessage(listOf(ContentItem.InputText("Watch ACP.")))
                                    agent.runtime.runningTurn.value?.join()
                                    val pending = assertIs<KodexAgentStateValue.ToolPending>(agent.runtime.state.value)
                                    assertEquals(mapOf(session.sessionId.value to turnId), assertIs<PendingAwait>(pending.events.single()).acpTargets)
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
                                            CliAwaitEventInput.AcpSessionStopped(session.sessionId.value, turnId),
                                            CliAwaitEventInput.Timeout(2_000),
                                        )),
                                    ).first()
                                    val stopped = assertIs<AwaitTriggeredEvent.AcpSessionStopped>(observed.triggered.single())
                                    assertEquals(turnId, stopped.turnId)
                                    assertEquals("end_turn", stopped.stopReason)
                                    verifyAcpLinearReadAndReconnect(acp, session.sessionId, stopped.latestSeq)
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
                                    assertEquals(turnId, assertIs<StableAcpSessionStoppedEvent>(commits.last()).turnId)

                                    val lateAgent = repo.open(repo.create(acpTestEnv.value))
                                    lateAgent.runtime.modify { it.initialize(KodexAgentSettings(acpTestModel, cwd = fixture.root.toString())) }
                                    lateAgent.runtime.submitUserMessage(listOf(ContentItem.InputText("Check the already stopped ACP turn.")))
                                    lateAgent.runtime.runningTurn.value?.join()
                                    val lateAwait = lateAgent.storage.getCommitsIn(
                                        0..lateAgent.storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent),
                                    ).single().commit
                                    assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(lateAwait).result)

                                    assertTrue(acp.submitPrompt(session.sessionId, prompt, "native-question").accepted)
                                    peer.prompts.receive()
                                    peer.replies.send("question")
                                    val nativeHook = peer.nextAcpHook<Notification.AcpAskUserCreated>()
                                    assertEquals("question", nativeHook.first)
                                    assertEquals("Continue?", nativeHook.second.entry.arguments.questions.single().question)
                                    val nativeAsk = assertNotNull(acp.getSession(session.sessionId).pendingAsk)
                                    assertEquals(AcpAskUserSource.AcpNative, nativeAsk.source)
                                    assertTrue(nativeAsk.arguments.questions.single().isOther)
                                    acp.streamSession(session.sessionId).first { event ->
                                        when (event) {
                                            is AcpSessionStreamEvent.Snapshot -> event.summary.state
                                            is AcpSessionStreamEvent.StateChanged -> event.state
                                        } == AcpSessionStateValue.AwaitingAnswer
                                    }
                                    assertEquals(0, acp.countCommitsIn(session.sessionId, 0, Int.MAX_VALUE, setOf(AcpCommitType.ToolCall)))
                                    val questionId = nativeAsk.arguments.questions.single().id
                                    acp.submitAcpAskUserAnswer(session.sessionId, nativeAsk.askId,
                                        AcpAskUserAnswer(mapOf(questionId to AcpAskUserQuestionAnswer(listOf("Continue")))),
                                    )
                                    peer.prompts.receive() // Answer resumes via session/prompt; no extra composer message.
                                    peer.replies.send("failed-after-answer")
                                    val failed = peer.nextAcpHook<Notification.AcpSessionStopped>()
                                    assertEquals("failed", failed.first)
                                    assertIs<Notification.AcpSessionStopped.Outcome.TurnFailed>(failed.second.outcome)
                                    assertEquals(0, acp.countCommitsIn(session.sessionId, 0, Int.MAX_VALUE, setOf(AcpCommitType.ToolCall)))
                                    verifyQueuedReplacementViaHttp(acp, peer, secondAcp.sessionId)
                                    peer.exitBridges.send(secondBridge)
                                    while (acp.getSession(secondAcp.sessionId).state !is AcpSessionStateValue.Detached) delay(10)
                                    otherBridge.assertManagedEnvironment(url, other.sessionId)
                                    checkNotNull(cloud.environmentHub.acpSessions).detachSession(other.sessionId)
                                    socket.cancelAndJoin()
                                    while (acp.getSession(session.sessionId).online) delay(10)
                                    withBearerBusinessHttpClient(url, localLogin, { config -> HttpClient(CIO) { config(this) } }) { local ->
                                        assertTrue(local.unary(G.getEnvironments, Unit, Unit).any { it.environmentId == acpTestEnv })
                                    }
                                    assertIs<AcpSessionStateValue.Detached>(acp.getSession(session.sessionId).state)
                                    assertTrue(acp.listClientConfigs().none { it.online })
                                    val offline = acp.submitPrompt(other.sessionId, prompt, "offline")
                                    assertTrue(offline.accepted)
                                    assertEquals(offline, acp.submitPrompt(other.sessionId, prompt, "offline"))
                                    val queued = acp.getSession(other.sessionId)
                                    assertTrue(queued.awaitingRecovery)
                                    assertEquals(listOf("offline"), queued.pendingInputs.map { entry -> entry.messageId })
                                    acp.stopSession(other.sessionId)
                                    val explicitStop = it.snapshots(
                                        G.awaitEvents, Unit, AwaitEventsRequest(listOf(
                                            CliAwaitEventInput.AcpSessionStopped(other.sessionId.value, "previous-turn"),
                                            CliAwaitEventInput.Timeout(2_000),
                                        )),
                                    ).first()
                                    val stoppedOffline = assertIs<AwaitTriggeredEvent.AcpSessionStopped>(explicitStop.triggered.single())
                                    assertEquals(AcpSessionStateValue.Stopped, stoppedOffline.state)
                                    assertEquals("user_stop", stoppedOffline.stopReason)
                                    val stoppedSummary = acp.getSession(other.sessionId)
                                    assertFalse(stoppedSummary.awaitingRecovery)
                                    assertTrue(stoppedSummary.pendingInputs.isEmpty())

                                    val beforeIncompatible = acp.listSessions(includeArchived = true).map { it.sessionId }.toSet()
                                    for ((profiles, bridgeEnv) in listOf(false to true, true to false)) {
                                        val olderPeer = AcpTestPeer()
                                        val olderSocket = launch {
                                            olderPeer.connect(http, url, environment, cloud, profiles, bridgeEnv)
                                        }
                                        try {
                                            val welcome = olderPeer.connected.await()
                                            cloud.environmentHub.environments.first { entries ->
                                                entries.any { env ->
                                                    env.environmentId == acpTestEnv && env.status == EnvironmentStatus.Online &&
                                                        env.connectionGeneration == welcome.connectionGeneration
                                                }
                                            }
                                            http.prepareRequest(url + P.spawnSession.pathTemplate) {
                                                method = HttpMethod.Post
                                                bearerAuth(operator)
                                                header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
                                                contentType(ContentType.Application.Json)
                                                setBody("""{"clientConfigId":"${main.id}","cwd":"/must-not-launch"}""")
                                            }.execute { response ->
                                                assertEquals(503, response.status.value)
                                                assertEquals(
                                                    BusinessErrorCode.UNAVAILABLE,
                                                    BusinessJson.decode(BusinessError.serializer(), response.bodyAsText()).code,
                                                )
                                            }
                                            assertNull(olderPeer.opens.tryReceive().getOrNull())
                                            assertEquals(
                                                beforeIncompatible,
                                                acp.listSessions(includeArchived = true).map { it.sessionId }.toSet(),
                                            )
                                        } finally {
                                            olderSocket.cancelAndJoin()
                                        }
                                    }
                                    verifyOfflineOtherAnswer(acp, session.sessionId)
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

private suspend fun verifyOfflineOtherAnswer(acp: AcpBusiness, sid: AcpSessionId) {
    while (acp.getSession(sid).online) delay(10)
    val legacyAsk = acp.createAcpAskUser(sid, AcpAskUserArgs(listOf(
        AcpAskUserQuestion("choice", "", "Which branch?", isOther = false,
            options = listOf(AcpAskUserQuestionOption("main", ""))),
    )))
    assertEquals(legacyAsk, acp.getSession(sid).pendingAsk)
    val otherAnswer = AcpAskUserAnswer(mapOf("choice" to AcpAskUserQuestionAnswer(listOf("next"))))
    val answered = acp.submitAcpAskUserAnswer(sid, legacyAsk.askId, otherAnswer)
    val persisted = acp.queryCommits(sid, 0, Int.MAX_VALUE,
        setOf(AcpCommitType.AskUserSnapshot), AcpCommitDirection.Desc, 1).records.single()
    val history = AcpContractJson.decodeFromString(AcpAskUserSnapshot.serializer(), persisted.payloadJson)
    assertEquals(legacyAsk.copy(answer = otherAnswer), answered)
    assertEquals(answered, history.entries.single { it.askId == legacyAsk.askId })
    val offline = acp.getSession(sid)
    assertFalse(offline.online)
    assertNull(offline.pendingAsk)
}

private suspend fun verifyQueuedReplacementViaHttp(acp: AcpBusiness, peer: AcpTestPeer, sid: AcpSessionId) {
    val old = listOf(AcpPromptPart.Text("original"))
    val replacement = listOf(AcpPromptPart.Text("replacement"))
    val original = acp.submitPrompt(sid, old, "start")
    assertTrue(original.accepted)
    peer.prompts.receive()
    val started = assertIs<AcpSessionStateValue.Running>(acp.getSession(sid).state)
    // A client that lost the original response must not cancel the turn it just started.
    assertEquals(original, acp.submitPrompt(sid, old, "start"))
    assertNull(peer.cancels.tryReceive().getOrNull())
    val queued = acp.submitPrompt(sid, replacement, "replace")
    assertTrue(queued.accepted)
    peer.cancels.receive()
    assertEquals(queued, acp.submitPrompt(sid, replacement, "replace"))
    assertEquals(listOf("replace"), acp.getSession(sid).pendingInputs.map { it.messageId })
    assertNull(withTimeoutOrNull(75L) { peer.prompts.receive() })
    assertNull(peer.cancels.tryReceive().getOrNull())
    peer.replies.send("cancelled")
    peer.prompts.receive()
    val next = assertIs<AcpSessionStateValue.Running>(acp.getSession(sid).state)
    assertTrue(started.turnId != next.turnId)
    peer.replies.send("cancelled")
}

private fun FrameMessage.AcpBridgeOpen.assertManagedEnvironment(url: String, sessionId: AcpSessionId) {
    assertEquals(
        mapOf("KODEX_ACP_SESSION_ID" to sessionId.value.toString(), "KODEX_BACKEND_URL" to url, "KODEX_BACKEND_TOKEN" to ""),
        environment,
    )
}

private suspend fun verifyAcpBusinessWithLocalLogin(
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
        assertEquals(SessionRef.Acp(own), entry.sessionRef)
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

private inline fun assertAcpClientConfigConflict(call: () -> Unit) {
    val failure = assertFailsWith<BusinessCallException> { call() }
    val error = assertIs<BusinessCallFailure.Reported>(failure.failure).error
    assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, error.code)
    assertEquals(BusinessEffect.NotApplied, error.effect)
}

private suspend fun verifyAcpLinearReadAndReconnect(acp: AcpBusiness, sessionId: AcpSessionId, latestSeq: Int) {
    val reconnected = assertIs<AcpSessionStreamEvent.Snapshot>(acp.streamSession(sessionId).first())
    assertEquals(latestSeq, reconnected.summary.latestSeq)

    val first = acp.readEvents(sessionId, afterSeq = -1, limit = 1)
    assertEquals(sessionId, first.sessionId)
    assertEquals(latestSeq, first.latestSeq)
    assertEquals(0, first.records.single().commitIndex)
    assertTrue(first.hasMore)
    val rest = acp.readEvents(sessionId, afterSeq = first.records.single().commitIndex)
    assertEquals((1..latestSeq).toList(), rest.records.map { it.commitIndex })
    assertFalse(rest.hasMore)
    val backwards = acp.readEvents(sessionId, beforeSeq = latestSeq + 1, limit = 1)
    assertEquals(rest.records.last(), backwards.records.single())
    assertTrue(backwards.hasMore)
    val messages = acp.readEvents(sessionId, afterSeq = -1, view = AcpReadView.Messages)
    assertTrue(messages.records.any { it.type == AcpCommitType.AssistantMessage })
    assertTrue(messages.records.none { it.type == AcpCommitType.TurnFinished })
    assertEquals(latestSeq, messages.latestSeq)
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
        "P04" to "{}",
        "P05" to """{"clientConfigId":"does-not-exist","cwd":"/work"}""", "P07" to "{}",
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
            "P06", "P07", "P08", "P10", "P11", "P12", "P13", "P14", "P23",
            "P24", "P25", "P26", "P27", "P28", "P29" -> missing
            "P18", "P20" -> BusinessErrorCode.INVALID_REQUEST
            else -> null
        }
        val method = if (route.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
        val path = route.pathTemplate.replace("{acpSessionId}", "99999")
            .replace("{askId}", "0")
            .replace("{commandId}", "command-1")
            .replace("{textKey}", "AAAAAAAAAAAAAAAAAAAAAA")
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

private suspend fun verifyClosedAcpSpawnBody(http: HttpClient, url: String, token: String) {
    for (body in listOf(
        """{"cwd":"/work"}""",
        """{"clientConfigId":null,"cwd":"/work"}""",
        """{"clientConfigId":"","cwd":"/work"}""",
        """{"clientConfigId":"custom","cwd":"/work","provider":"agy"}""",
        """{"clientConfigId":"custom","cwd":"/work","environmentName":"ACP fixture"}""",
    )) {
        http.prepareRequest(url + P.spawnSession.pathTemplate) {
            method = HttpMethod.Post
            bearerAuth(token)
            header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
            contentType(ContentType.Application.Json)
            setBody(body)
        }.execute { response ->
            assertEquals(400, response.status.value)
            assertEquals(BusinessErrorCode.INVALID_REQUEST, BusinessJson.decode(BusinessError.serializer(), response.bodyAsText()).code)
        }
    }
}

private class AcpTestPeer {
    val connected = CompletableDeferred<FrameMessage.BackendWelcome>()
    val prompts = Channel<Unit>(1)
    val cancels = Channel<Unit>(1)
    val replies = Channel<String>(1)
    val finishLiveText = Channel<Unit>(1)
    val opens = Channel<FrameMessage.AcpBridgeOpen>(8)
    val exitBridges = Channel<FrameMessage.AcpBridgeOpen>(1)
    val directories = Channel<Pair<String, String>>(8)
    val sessionCloses = Channel<String>(8)
    val bridgeCloses = Channel<String>(8)
    private val hooks = Channel<EnvironmentOperation.InvokeEnvironmentHook>(16)

    suspend inline fun <reified N : Notification> nextAcpHook(): Pair<String, N> {
        while (true) {
            val hook = hooks.receive()
            val notification = Json.decodeFromString(Notification.serializer(), hook.payloadJson)
            if (notification is N) return hook.hookName to notification
        }
    }

    suspend fun connect(
        http: HttpClient, url: String, bearer: String, cloud: CloudBackendHandle,
        profiles: Boolean = true, bridgeEnvironment: Boolean = true,
    ) {
        http.webSocket(urlString = "ws://${url.substringAfter("://")}$AgentConnectWebSocketPath", request = {
            bearerAuth(bearer)
            if (profiles) header(EnvironmentAcpClientProfilesHeader, "1")
            if (bridgeEnvironment) header(EnvironmentAcpBridgeEnvironmentHeader, "1")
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
                "acp-test", EnvironmentCapabilities(maxFrameBytes = 256),
            ))
            val decoders = mutableMapOf<String, AcpStreamLineDecoder>()
            val commands = mutableMapOf<String, String>()
            fun profileOptions(value: String) =
                """[{"id":"model","name":"Model","type":"select","currentValue":"$value","options":[{"value":"fast","name":"Fast"},{"value":"quality","name":"Quality"}]}]"""
            for (incomingFrame in incoming) {
                if (incomingFrame !is Frame.Text) continue
                val raw = incomingFrame.readText()
                when (val frame = EnvironmentControlJson.decodeFromString(FrameMessage.serializer(), raw)) {
                    is FrameMessage.BackendWelcome -> connected.complete(frame)
                    is FrameMessage.AcpBridgeOpen -> {
                        decoders[frame.bridgeId] = AcpStreamLineDecoder()
                        commands[frame.bridgeId] = frame.command
                        opens.send(frame)
                        send(FrameMessage.AcpBridgeStatePush(frame.generation, frame.bridgeId, AcpBridgeState.Ready))
                    }
                    is FrameMessage.AcpBridgeClose -> {
                        decoders.remove(frame.bridgeId)
                        commands.remove(frame.bridgeId)
                        bridgeCloses.send(frame.bridgeId)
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
                                    directories.send(frame.bridgeId to cwd)
                                    val session = if (cwd == "/agent-bound") "test-session-cli" else "test-session"
                                    val options = if (commands.getValue(frame.bridgeId) == acpTestMainCommand) "[]" else profileOptions("fast")
                                    """{"sessionId":"$session","configOptions":$options}"""
                                }
                                "session/set_config_option" -> {
                                    val value = request.getValue("params").jsonObject.getValue("value").jsonPrimitive.content
                                    """{"configOptions":${profileOptions(value)}}"""
                                }
                                "session/close" -> {
                                    sessionCloses.send(frame.bridgeId)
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
                                            "failed-after-answer" -> {
                                                reply("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"test-session","update":{"sessionUpdate":"tool_call_update","toolCallId":"question","status":"completed"}}}""")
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
