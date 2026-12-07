package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.httpAcpBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val cloudAcpScheduleEndToEndTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null ||
        System.getenv("KODEX_TEST_CLOUD_REDIS_URI") == null
    ) TestConfig.disable() else TestConfig,
) {
    test("a daemon ACP subprocess schedules itself; detached delivery, offline cron and deletion settle") {
        withTimeout(40.seconds) {
            withAcpTestFixture { fixture, turns, wakeups, prefix ->
                val environment = EnvironmentId("fixture")
                val bridge = CloudEnvironmentRuntimeBridge(fixture.database.ioDispatcher)
                lateinit var schedules: ScheduleRepository
                withBackendServicesWithPersistence(
                    home = Path(fixture.root.toString(), "schedule-home"),
                    codexHome = Path(fixture.root.toString(), "schedule-codex"),
                    agentsHome = Path(fixture.root.toString(), "schedule-agents"),
                    defaults = defaultBackendSettings().copy(sessionTitle = SessionTitleSettings(enabled = false)),
                    turnStore = turns,
                    createClient = { mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } } },
                    openOAuthListener = { _, _, _ -> error("No OAuth in this fixture") },
                    createPersistence = { owner, dependencies, admission ->
                        createPostgresBackendPersistence(owner, fixture.database, dependencies, admission, environmentBridge = bridge)
                            .also { schedules = it.scheduleRepository }
                    },
                ) { services ->
                    withCloudBackendServer(
                        CloudBackendServerConfig(port = 0, insecureHttp = true, commandAdmissionNamespace = fixture.admissionNamespace, turnKeyPrefix = prefix),
                        fixture.database, fixture.tokens, services, CloudOAuthCallbackHub(), { true },
                        environmentBridge = bridge, sharedRedis = fixture.redis,
                        turnStore = turns, turnWakeupSource = wakeups.asTurnWakeupSource(), enableTurnWakeupWorker = false,
                    ) { cloud ->
                        val url = "http://127.0.0.1:${cloud.boundPort}"
                        val script = fixture.root.resolve("scheduled_acp_fixture.py")
                        Files.writeString(script, scheduleTestProcess())
                        val cli = System.getenv("KODEX_TEST_CLOUD_CLI").orEmpty()
                        val auth = fixture.root.resolve("auth.yml")
                        writeAcpCliLogin(auth, url, fixture.operator.plaintextToken)
                        withScheduleTestDaemon(url, environment, fixture, cli, auth.toString()) { stopDaemon ->
                            cloud.environmentHub.environments.first { entries ->
                                entries.any { it.environmentId == environment && cloud.environmentHub.activeGeneration(environment) != null }
                            }
                            withTestBearerBusiness(url, fixture.operator.plaintextToken) { ports ->
                                val acp = httpAcpBusiness(ports.http)
                                val profile = acp.upsertClientConfig(
                                    name = "schedule probe", environmentId = environment.value, command = "python3",
                                    args = listOf(script.toString(), auth.toString(), cli),
                                )
                                val sid = acp.spawnSession(cwd = fixture.root.toString(), clientConfigId = profile.id).sessionId
                                val receipt = acp.submitPrompt(sid, listOf(AcpPromptPart.Text("install schedule")), "install-schedule")
                                assertEquals(AcpSubmitDisposition.Direct, receipt.disposition)
                                var settled = receipt
                                while (settled.status == AcpSubmitStatus.Starting) {
                                    delay(15)
                                    settled = assertNotNull(acp.getSubmitReceipt(sid, receipt.commandId))
                                }
                                assertEquals(AcpSubmitStatus.Started, settled.status)
                                while (acp.getSession(sid).state is AcpSessionStateValue.Running) delay(15)
                                assertEquals(AcpCommitType.TurnFinished, acp.readEvents(sid).records.last().type)
                                val created = ports.global.listAcpSessionSchedules(sid).single()
                                assertEquals(ScheduleTarget.AcpSession(sid), created.target)
                                checkNotNull(cloud.environmentHub.acpSessions).detachSession(sid)
                                assertIs<AcpSessionStateValue.Detached>(acp.getSession(sid).state)
                                while (acp.readEvents(sid).records.count { it.type == AcpCommitType.TurnFinished } < 2) delay(15)
                                assertTrue(acp.readEvents(sid).records.any { it.type == AcpCommitType.UserMessage && "self reminder" in it.payloadJson })
                                while (ports.global.listAcpSessionSchedules(sid).isNotEmpty()) delay(15)

                                stopDaemon()
                                while (acp.getSession(sid).online) delay(15)
                                val agent = services.sessionRepository.create(environment.value)
                                val target = ScheduleTarget.AcpSession(sid)
                                val cron = schedules.create(target, Clock.System.now() + 1.seconds, "* * * * *", "offline tick")
                                assertFailsWith<IllegalArgumentException> {
                                    schedules.create(
                                        ScheduleTarget.AcpSession(AcpSessionId(sid.value + 900)),
                                        Clock.System.now() + 1.seconds, description = "missing target",
                                    )
                                }
                                val builtIn = ports.global.createSchedule(agent, ScheduleTriggerSpec.DelaySeconds(1), "built-in still fires")
                                while (schedules.list(target).single().triggerAt <= cron.triggerAt ||
                                    schedules.list(agent).isNotEmpty()
                                ) delay(15)
                                val control = assertIs<TurnControl.Steer>(turns.peekControl(agent)?.control)
                                assertEquals(StableScheduleEvent(builtIn.scheduleId, builtIn.description), control.events.single())
                                val failed = acp.readEvents(sid).records.single { it.type == AcpCommitType.Error }
                                assertTrue("offline tick" in failed.payloadJson && "\"schedule_id\":${cron.scheduleId}" in failed.payloadJson)
                                assertTrue(acp.deleteSession(sid))
                                assertTrue(schedules.list(target).isEmpty())
                            }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun CoroutineScope.withScheduleTestDaemon(
    url: String, environment: EnvironmentId, fixture: FrontendHttpFixture, cli: String, auth: String,
    block: suspend (suspend () -> Unit) -> Unit,
) {
    if (cli.isEmpty()) {
        val daemon = ClientAgentDaemon(ClientAgentConfig(
            url, fixture.environment.plaintextToken, environment, "scheduled ACP fixture",
            allowInsecureLoopback = true,
        ))
        daemon.start()
        try {
            daemon.state.first { it is ClientAgentSessionState.Connected }
            block { daemon.shutdown() }
        } finally {
            withContext(NonCancellable) { daemon.shutdown() }
        }
    } else {
        withNativeAcpDaemon(url, environment, fixture, cli, auth, block)
    }
}

internal fun writeAcpCliLogin(auth: java.nio.file.Path, url: String, token: String) {
    Files.writeString(auth, "backend_url: $url\nclient_token: $token\n")
}

internal suspend fun withNativeAcpDaemon(
    url: String, environment: EnvironmentId, fixture: FrontendHttpFixture, cli: String, auth: String,
    block: suspend (suspend () -> Unit) -> Unit,
) {
    require(File(cli).canExecute()) { "KODEX_TEST_CLOUD_CLI must be an executable native CLI" }
    val home = Files.createDirectory(fixture.root.resolve("native-daemon"))
    val daemonConfig = Path(home.toString(), "daemon-auth.yml")
    ClientAgentConfigStore.save(daemonConfig, ClientAgentConfig(
        url, fixture.environment.plaintextToken, environment, "Native ACP fixture", allowInsecureLoopback = true,
    ))
    val process = ProcessBuilder(
        cli, "daemon", "run", "--config", daemonConfig.toString(),
    ).directory(home.toFile()).redirectErrorStream(true).redirectOutput(home.resolve("daemon.log").toFile()).apply {
        environment().keys.removeIf { it.startsWith("KODEX_") }
        environment()["HOME"] = home.toString()
        environment()["KODEX_HOME"] = home.toString()
        environment()["KODEX_AUTH_CONFIG"] = auth
        environment()["KODEX_BACKEND_TOKEN"] = "fixture-daemon-inherited-sentinel"
        environment()["KODEX_AGENT_TOKEN"] = fixture.environment.plaintextToken
        environment()["KODEX_AGENT_ID"] = "900"
    }.start()
    suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        if (process.isAlive) process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor()
        }
    }
    try {
        block { stop() }
    } finally {
        stop()
    }
}

private fun scheduleTestProcess(): String {
    val request = BusinessJson.encode(
        BusinessRequests.CreateSchedule.serializer(),
        BusinessRequests.CreateSchedule(ScheduleTriggerSpec.DelaySeconds(5), "self reminder"),
    )
    val schedulePath = GlobalBusinessRoutes.createAcpSessionSchedule.pathTemplate
    return """
        import json, os, subprocess, sys, time, urllib.request, uuid

        auth, cli = sys.argv[1:]
        sid = os.environ["KODEX_ACP_SESSION_ID"]
        external = "test-process-" + sid
        assert not os.environ.get("KODEX_AGENT_ID")
        assert not os.environ.get("KODEX_AGENT_TOKEN")
        assert os.environ.get("KODEX_BACKEND_TOKEN") == ""
        os.environ["KODEX_AUTH_CONFIG"] = auth

        def schedule():
            if cli:
                for args in [
                    ["terminal", "list"], ["mcp", "list"], ["acp", "status"],
                    ["schedule", "create", "--delay-seconds", "5", "--description", "self reminder"], ["schedule", "list"],
                ]:
                    subprocess.run([cli, *args], check=True, capture_output=True, timeout=5)
                return
            url = os.environ["KODEX_BACKEND_URL"] + "$schedulePath".replace("{acpSessionId}", sid)
            headers = {
                "Authorization": "Bearer " + next(line.removeprefix("client_token: ").strip()
                    for line in open(auth) if line.startswith("client_token: ")),
                "X-Kodex-Protocol": "$BackendBusinessProtocol",
                "Accept": "application/json",
                "Content-Type": "application/json",
                "$BusinessCommandNonceHeader": str(int(time.time() * 1000)) + "." + str(uuid.uuid4()),
            }
            req = urllib.request.Request(url, data=b'''$request''', headers=headers, method="POST")
            with urllib.request.urlopen(req, timeout=5) as response:
                assert response.status == 200

        for line in sys.stdin:
            rpc = json.loads(line)
            method = rpc["method"]
            if "id" not in rpc:
                continue
            result = {}
            if method == "initialize":
                result = {"protocolVersion": 1}
            elif method in ("session/new", "session/resume"):
                assert method == "session/new" or rpc["params"]["sessionId"] == external
                result = {"sessionId": external}
            elif method == "session/prompt":
                if rpc["params"]["prompt"][0]["text"] == "install schedule":
                    schedule()
                result = {"stopReason": "end_turn"}
            print(json.dumps({"jsonrpc": "2.0", "id": rpc["id"], "result": result}), flush=True)
    """.trimIndent()
}
