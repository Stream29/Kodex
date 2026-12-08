package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.httpAcpBusiness
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val acpEnv = EnvironmentId("fixture")
private val otherEnv = EnvironmentId("local-cli-other")
private val localCli = System.getenv("KODEX_TEST_CLOUD_CLI")?.takeIf(String::isNotBlank)
private val fixtureJson = Json { ignoreUnknownKeys = true }
private const val askPayload = """{"questions":[{"id":"q","header":"Fixture","question":"Proceed?"}]}"""
private const val pendingEvent = """{"events":[{"type":"timeout","duration_ms":180000}]}"""

val cloudAcpLocalCliAuthTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null ||
        System.getenv("KODEX_TEST_CLOUD_REDIS_URI") == null || localCli == null
    ) TestConfig.disable() else TestConfig,
) {
    test("native ACP subcommands use the matching local login, including after the old 900-second boundary") {
        withTimeout(65.seconds) {
            withLocalCliAcp { f ->
                val sid = f.spawn()
                val original = f.bridge(sid)
                assertEquals("session/new", original.method)
                val generation = f.hub.activeGeneration(acpEnv)
                val calls = listOf(
                    listOf("environment", "list") to "Native ACP fixture",
                    listOf("tool", "list") to "kodex read-only-fixture",
                    listOf("read-only-fixture", "probe", "--json", """{"label":"acp"}""") to "cloud-http:acp",
                )
                for ((args, marker) in calls) {
                    assertContains(f.shell(args).success(), marker)
                    assertContains(f.child(sid, args).success(), marker)
                }

                f.clockOffset.set(901L) // Same clock that used to expire Bridge credentials.
                for ((args, marker) in calls) assertContains(f.child(sid, args).success(), marker)
                assertEquals(generation, f.hub.activeGeneration(acpEnv))
                assertEquals(original, f.bridge(sid))

                Files.delete(f.auth)
                f.assertMissingLogin(sid)
                Files.writeString(f.auth, """
                    backend_url: ${f.url}
                    daemon:
                      token: ${f.fixture.environment.plaintextToken}
                      environment_id: ${acpEnv.value}
                      display_name: fixture
                      allow_insecure_loopback: true
                """.trimIndent())
                f.assertMissingLogin(sid)
                writeAcpCliLogin(f.auth, "${f.url}/other-backend", f.login.plaintextToken)
                f.assertMissingLogin(sid)

                assertTrue(f.fixture.tokens.revokeToken(f.login.record.tokenId))
                writeAcpCliLogin(f.auth, f.url, f.login.plaintextToken)
                withTestBearerBusiness(f.url, f.login.plaintextToken) { revoked ->
                    val failure = kotlin.test.assertFailsWith<BusinessCallException> {
                        revoked.global.getEnvironments()
                    }
                    assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
                }
                val envList = listOf("environment", "list")
                val rejected = f.child(sid, envList).failure()
                assertContains(rejected, "UNAUTHENTICATED")
                assertContains(f.shell(envList).failure(), "UNAUTHENTICATED")
                f.replaceLogin()
                assertContains(f.child(sid, listOf("environment", "list")).success(), "Native ACP fixture")
                assertEquals(original, f.bridge(sid))
                assertEquals(generation, f.hub.activeGeneration(acpEnv))
                assertEquals(AcpCommitType.TurnFinished, f.acp.readEvents(sid).records.last().type)
            }
        }
    }

    test("native CLI defaults and overrides target ACP sessions, but terminal spawn has no Bridge default") {
        withTimeout(55.seconds) {
            withLocalCliAcp { f ->
                val own = f.spawn()
                val other = f.spawn()
                assertEquals(own.value, f.child(own, listOf("acp", "status")).sessionId())
                assertEquals(other.value, f.child(own, listOf("acp", "status", "--session", "${other.value}")).sessionId())

                for ((target, selector) in listOf(own to emptyList(), other to listOf("--acp-session", "${other.value}"))) {
                    f.child(own, listOf("schedule", "create", "--delay-seconds", "3600", "--description", "target check") + selector).success()
                    val schedule = f.ports.global.listAcpSessionSchedules(target).single()
                    assertContains(f.child(own, listOf("schedule", "list") + selector).success(), "target check")
                    assertTrue(f.ports.global.deleteSchedule(schedule.scheduleId))

                    val waiting = f.start(own, listOf("ask", "create", "--wait", "--json", askPayload) + selector)
                    val entry = awaitLocal { f.acp.getSession(target).pendingAsk }
                    val answer = AcpAskUserAnswer(mapOf("q" to AcpAskUserQuestionAnswer(listOf("Yes"))))
                    f.acp.submitAcpAskUserAnswer(target, entry.askId, answer)
                    assertEquals(answer, fixtureJson.decodeFromString<AcpAskUserAnswer>(f.result(waiting).success()))
                }

                assertEquals(acpEnv.value, f.child(own, f.terminalArgs("printf single")).terminal().environmentId)
                f.withSecondEnvironment {
                    f.child(own, f.terminalArgs("printf ambiguous")).failure()
                    val explicit = f.child(own, f.terminalArgs("printf explicit", otherEnv)).terminal()
                    assertEquals(otherEnv.value, explicit.environmentId)
                    assertContains(explicit.output, "explicit")
                }
            }
        }
    }

    test("closing or disconnecting a native Bridge kills CLI waits and releases server stream leases, not local login or independent work") {
        withTimeout(110.seconds) {
            withLocalCliAcp { f ->
                val own = f.spawn()
                val other = f.spawn()
                f.withSecondEnvironment {
                    val terminal = f.child(own, f.terminalArgs("sleep 180", otherEnv, yieldMs = 5)).terminal()
                    f.child(own, listOf("schedule", "create", "--delay-seconds", "3600", "--description", "independent")).success()
                    try {
                        for (disconnect in listOf(false, true)) for (ask in listOf(true, false)) {
                            val args = if (ask) {
                                listOf("ask", "create", "--wait", "--json", askPayload, "--acp-session", "${other.value}")
                            } else listOf("event", "await", "--json", pendingEvent)
                            val original = f.bridge(own)
                            val originalHistory = f.acp.readEvents(own).records
                            val tag = f.start(own, args)
                            val child = f.process(tag)
                            f.awaitStreamBusy(true)
                            assertTrue(child.isAlive)

                            if (disconnect) {
                                val live = synchronized(f.hub.stateLock) { f.hub.liveSessions.getValue(acpEnv) }
                                f.hub.detachSession(live, DisconnectReason.SocketClosed)
                                awaitLocal { f.hub.activeGeneration(acpEnv)?.takeIf { it != live.generation } }
                            } else checkNotNull(f.hub.acpSessions).detachSession(own)
                            awaitLocal { Unit.takeUnless { child.isAlive } }
                            f.awaitStreamBusy(false)
                            if (ask) {
                                val pending = checkNotNull(f.acp.getSession(other).pendingAsk)
                                f.acp.submitAcpAskUserAnswer(other, pending.askId,
                                    AcpAskUserAnswer(mapOf("q" to AcpAskUserQuestionAnswer(listOf("Yes")))))
                            }
                            assertContains(f.shell(listOf("environment", "list")).success(), "Native ACP fixture")
                            assertEquals("independent", f.ports.global.listAcpSessionSchedules(own).single().description)
                            assertEquals(EnvironmentTerminalStatus.Running, f.ports.global.getEnvironmentTerminalDetails(terminal.ref).status)

                            val resumed = f.child(own, listOf("acp", "status"))
                            assertEquals(own.value, resumed.sessionId())
                            val rebuilt = f.bridge(own)
                            assertNotEquals(original.pid, rebuilt.pid)
                            assertTrue(rebuilt.method in setOf("session/resume", "session/load"))
                            assertEquals(originalHistory, f.acp.readEvents(own).records.take(originalHistory.size))
                        }
                    } finally {
                        withContext(NonCancellable) { f.ports.global.killEnvironmentTerminal(terminal.ref) }
                    }
                }
            }
        }
    }
}

private suspend fun withLocalCliAcp(block: suspend (LocalCliAcpFixture) -> Unit) {
    withAcpTestFixture { fixture, turns, wakeups, prefix ->
        val mcp = startHttpMcp()
        try {
            val bridge = CloudEnvironmentRuntimeBridge(fixture.database.ioDispatcher)
            val seconds = AtomicLong()
            val hub = EnvironmentConnectionHub(fixture.tokens,
                config = EnvironmentHubConfig(deadTimeoutMillis = 1_200_000),
                clock = object : Clock {
                    override fun now() = Clock.System.now() + seconds.get().seconds
                })
            withBackendServicesWithPersistence(
                home = Path(fixture.root.toString(), "home"),
                codexHome = Path(fixture.root.toString(), "codex"),
                agentsHome = Path(fixture.root.toString(), "agents"),
                defaults = defaultBackendSettings().copy(
                    sessionTitle = SessionTitleSettings(enabled = false),
                    mcpServers = mapOf("read-only-fixture" to McpServerConfiguration.StreamableHttp(
                        url = "http://127.0.0.1:${mcp.address.port}/mcp",
                    )),
                ),
                turnStore = turns,
                createClient = { mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } } },
                openOAuthListener = { _, _, _ -> error("No OAuth in this fixture") },
                createPersistence = { owner, dependencies, admission ->
                    createPostgresBackendPersistence(owner, fixture.database, dependencies, admission, environmentBridge = bridge)
                },
            ) { services ->
                withCloudBackendServer(
                    CloudBackendServerConfig(port = 0, insecureHttp = true, sseMaxPerCredential = 1,
                        commandAdmissionNamespace = fixture.admissionNamespace, turnKeyPrefix = prefix),
                    fixture.database, fixture.tokens, services, CloudOAuthCallbackHub(), { true },
                    environmentHub = hub, environmentBridge = bridge, sharedRedis = fixture.redis,
                    turnStore = turns, turnWakeupSource = wakeups.asTurnWakeupSource(), enableTurnWakeupWorker = false,
                ) { cloud ->
                    val url = "http://127.0.0.1:${cloud.boundPort}"
                    val cli = checkNotNull(localCli)
                    val auth = fixture.root.resolve("auth.yml")
                    val login = fixture.tokens.createToken("local user CLI")
                    writeAcpCliLogin(auth, url, login.plaintextToken)
                    val script = fixture.root.resolve("local-cli-acp.py")
                    checkNotNull(LocalCliAcpFixture::class.java.getResourceAsStream("/local-cli-acp.py")).use { Files.copy(it, script) }
                    withNativeAcpDaemon(url, acpEnv, fixture, cli, auth.toString()) {
                        awaitLocal { hub.activeGeneration(acpEnv) }
                        withTestBearerBusiness(url, fixture.operator.plaintextToken) { ports ->
                            val acp = httpAcpBusiness(ports.http)
                            val profile = acp.upsertClientConfig(name = "Native local CLI", environmentId = acpEnv.value,
                                command = "python3", args = listOf(script.toString(), fixture.root.toString(), cli))
                            block(LocalCliAcpFixture(fixture, url, hub, ports, acp, profile.id, cli, auth, login, seconds))
                        }
                    }
                }
            }
        } finally {
            mcp.stop(0)
        }
    }
}

private class LocalCliAcpFixture(
    val fixture: FrontendHttpFixture,
    val url: String,
    val hub: EnvironmentConnectionHub,
    val ports: TestBusinessPorts,
    val acp: AcpBusiness,
    private val profile: String,
    private val cli: String,
    val auth: java.nio.file.Path,
    var login: IssuedDeviceToken,
    val clockOffset: AtomicLong,
) {
    private var sequence = 0
    private val secrets = mutableSetOf(login.plaintextToken, fixture.environment.plaintextToken, fixture.operator.plaintextToken)

    suspend fun spawn() = acp.spawnSession(profile, fixture.root.toString()).sessionId

    suspend fun bridge(sid: AcpSessionId): FixtureBridge =
        fixtureJson.decodeFromString(awaitLocal { read("${sid.value}.bridge") })

    fun replaceLogin() {
        login = fixture.tokens.createToken("new local user CLI")
        secrets += login.plaintextToken
        writeAcpCliLogin(auth, url, login.plaintextToken)
    }

    suspend fun assertMissingLogin(sid: AcpSessionId) {
        val args = listOf("environment", "list")
        val child = child(sid, args)
        assertContains(child.failure(), "Missing cloud backend token")
        assertEquals(shell(args).failure(), child.failure())
    }

    suspend fun start(sid: AcpSessionId, args: List<String>): String {
        val tag = "fixture-command-${sequence++}"
        assertEquals(AcpSubmitDisposition.Direct, acp.submitPrompt(
            sid, listOf(AcpPromptPart.Text(Json.encodeToString(FixtureInvocation(tag, args)))), tag,
        ).disposition)
        awaitLocal { read("$tag.pid") }
        awaitLocal { Unit.takeUnless { acp.getSession(sid).state is AcpSessionStateValue.Running } }
        return tag
    }

    suspend fun process(tag: String): ProcessHandle =
        ProcessHandle.of(awaitLocal { read("$tag.pid") }.toLong()).orElseThrow()

    suspend fun result(tag: String): FixtureCliResult =
        fixtureJson.decodeFromString<FixtureCliResult>(awaitLocal { read("$tag.result") }).checkOutput()

    suspend fun child(sid: AcpSessionId, args: List<String>): FixtureCliResult = result(start(sid, args))

    suspend fun shell(args: List<String>): FixtureCliResult = withContext(Dispatchers.IO) {
        val out = fixture.root.resolve("shell.out").toFile()
        val err = fixture.root.resolve("shell.err").toFile()
        val process = ProcessBuilder(listOf("/bin/sh", "-c", "exec \"\$@\"", "sh", cli) + args)
            .directory(fixture.root.toFile()).redirectOutput(out).redirectError(err).apply {
                environment().keys.removeIf { it.startsWith("KODEX_") }
                environment()["HOME"] = fixture.root.toString()
                environment()["KODEX_HOME"] = fixture.root.toString()
                environment()["KODEX_AUTH_CONFIG"] = auth.toString()
                environment()["KODEX_BACKEND_URL"] = url
            }.start()
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Local shell CLI did not exit")
            FixtureCliResult(process.exitValue(), out.readText(), err.readText()).checkOutput()
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    suspend fun awaitStreamBusy(busy: Boolean) {
        withTestBearerBusiness(url, login.plaintextToken) { reader ->
            awaitLocal(timeoutSeconds = 25) {
                val request = AwaitEventsRequest(listOf(CliAwaitEventInput.Timeout(1)))
                val isBusy = try {
                    assertTrue(reader.http.snapshots(GlobalBusinessRoutes.awaitEvents, Unit, request).first().timedOut)
                    false
                } catch (failure: BusinessCallException) {
                    assertEquals(BusinessErrorCode.BUSY, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
                    true
                }
                Unit.takeIf { isBusy == busy }
            }
        }
    }

    suspend fun withSecondEnvironment(block: suspend () -> Unit) = coroutineScope {
        val credential = fixture.tokens.createToken("second daemon", TokenRole.EnvironmentAgent, otherEnv)
        val daemon = ClientAgentDaemon(ClientAgentConfig(url, credential.plaintextToken, otherEnv, otherEnv.value,
            allowInsecureLoopback = true))
        try {
            daemon.start()
            awaitLocal { hub.activeGeneration(otherEnv) }
            block()
        } finally {
            withContext(NonCancellable) { daemon.shutdown() }
        }
    }

    fun terminalArgs(command: String, environment: EnvironmentId? = null, yieldMs: Int = 1000) =
        listOf("terminal", "spawn", "--no-login", "--no-tty", "--cwd", fixture.root.toString(), "--yield-ms", "$yieldMs") +
            (environment?.let { listOf("--env", it.value) } ?: emptyList()) + command

    private fun read(name: String): String? = fixture.root.resolve(name).takeIf(Files::isRegularFile)?.let(Files::readString)

    private fun FixtureCliResult.checkOutput(): FixtureCliResult {
        assertFalse(secrets.any { it in stdout || it in stderr }, "CLI output must not expose credentials")
        return this
    }
}

@Serializable
private data class FixtureBridge(val pid: Long, val method: String)

@Serializable
private data class FixtureInvocation(val tag: String, val args: List<String>)

@Serializable
private data class FixtureCliResult(val code: Int, val stdout: String, val stderr: String) {
    fun success(): String {
        assertEquals(0, code, stderr)
        return stdout
    }
    fun failure(): String {
        assertNotEquals(0, code)
        return stderr
    }
    fun sessionId() = fixtureJson.parseToJsonElement(success()).jsonObject.getValue("session_id").jsonPrimitive.content.toInt()
    fun terminal() = fixtureJson.decodeFromString<EnvironmentTerminalOutputResult>(success())
}

private suspend fun <T : Any> awaitLocal(timeoutSeconds: Int = 10, read: suspend () -> T?): T =
    withTimeout(timeoutSeconds.seconds) {
        var value = read()
        while (value == null) {
            delay(25)
            value = read()
        }
        value
    }
