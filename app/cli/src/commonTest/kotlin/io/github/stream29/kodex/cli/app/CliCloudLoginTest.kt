package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.cli.contract.StdinSpec
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.KodexAuthConfigEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

private const val BackendUrl = "https://kodex.example.com/base"
private const val IssuedToken = "issued-secret-token"

@OptIn(ExperimentalCoroutinesApi::class)
class TuiStartupRecoveryTest {
    @kotlin.test.Test fun retriesTemporaryPreflightWithDiagnosticsOnlyUntilTheScreenStarts() = runTest {
        var calls = 0
        val output = mutableListOf<String>()
        retryTuiStartup(output::add) { started ->
            if (++calls == 1) {
                checkCloudBackendSessionResponse(503, TestCliProtocolVersion, IssuedToken, "retry-id") { "gateway down" }
            }
            started()
        }
        assertEquals(2, calls)
        assertContains(output.single(), "HTTP 503; requestId=retry-id")
        assertContains(output.single(), "gateway down")
        assertContains(output.single(), "Retrying in 1s")
        assertFailsWith<CloudBackendAuthenticationRequiredException> {
            retryTuiStartup({ error("Must not auto-retry authentication") }) {
                checkCloudBackendSessionResponse(401, TestCliProtocolVersion, IssuedToken) { "sign-in required" }
            }
        }
    }

    @kotlin.test.Test fun cancellingBackoffDoesNotStartAnotherAttempt() = runTest {
        var calls = 0
        val startup = launch {
            retryTuiStartup<Unit>({}) {
                calls++
                throw TemporaryCloudPreflightFailure("GET /api/v1/auth/session: timeout", null, null)
            }
        }
        runCurrent()
        startup.cancelAndJoin()
        advanceTimeBy(60_000)
        assertEquals(1, calls)
    }
}

val cliCloudLoginTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("config login prompts for a URL, defaults to browser, and reuses the saved URL for renewal") {
        withLoginSandbox { sandbox ->
            val fs = SystemCoroutineFileSystem
            val path = Path(sandbox, "auth-override.yml")
            val env = mapOf(KodexAuthConfigEnvironmentVariable to path.toString())
            val prompts = ArrayDeque(listOf("$BackendUrl/", "", ""))
            val receivedTargets = mutableListOf<CloudDeviceLoginTarget>()
            val login = CliCloudLogin(
                terminal = CliLoginTerminal(
                    isInteractive = { true },
                    prompt = { prompts.removeFirst() },
                    readHiddenPassword = { fail("Default browser choice must not read a password") },
                ),
                browserLogin = { url, target, allowInsecure ->
                    assertEquals(BackendUrl, url)
                    assertTrue(allowInsecure)
                    receivedTargets += target
                    IssuedToken
                },
            )
            repeat(2) {
                val stdout = mutableListOf<String>()
                assertEquals(0, parseLoginCommand(listOf("config", "login")) { command, _ ->
                    executeCliConfigCommand(
                        command,
                        env = env::get,
                        defaultHome = { fail("KODEX_AUTH_CONFIG must take precedence") },
                        verifyConnection = { url, token ->
                            assertEquals(BackendUrl, url)
                            assertEquals(IssuedToken, token)
                        },
                        writeStdout = stdout::add,
                        login = login,
                    )
                })
                assertFalse(IssuedToken in stdout.single())
                assertEquals(PartialClientConfig(BackendUrl, IssuedToken), ClientConfigStore.load(path, fs))
            }
            assertTrue(prompts.isEmpty())
            assertEquals(List(2) { CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex CLI") }, receivedTargets)
        }
    }

    test("password stdin passes the supplied password without trimming and never prompts on a pipe") {
        withLoginSandbox { sandbox ->
            val path = Path(sandbox, "auth.yml")
            val secret = "  significant whitespace  "
            var passwordReads = 0
            var issuances = 0
            val login = CliCloudLogin(
                terminal = CliLoginTerminal(
                    isInteractive = { false },
                    prompt = { fail("Non-interactive password sign-in must not prompt") },
                    readHiddenPassword = { fail("Non-interactive password sign-in must not read a console") },
                ),
                browserLogin = { _, _, _ -> fail("Explicit password sign-in must not start browser authorization") },
                passwordLogin = { url, user, password, target, _ ->
                    assertEquals(BackendUrl, url)
                    assertEquals("admin", user)
                    assertEquals(secret, password)
                    assertEquals(CloudDeviceLoginRole.Frontend, target.role)
                    issuances++
                    IssuedToken
                },
            )
            suspend fun run(vararg options: String): Int = parseLoginCommand(
                listOf("config", "login", "--no-verify", "--backend-url", BackendUrl) + options,
                readStdin = { spec ->
                    assertTrue(spec.secret)
                    passwordReads++
                    "$secret\r\n"
                },
            ) { command, stdin ->
                executeCliConfigCommand(
                    command,
                    stdin,
                    env = { null },
                    defaultHome = { sandbox },
                    writeStdout = { out -> assertFalse(IssuedToken in out || secret in out) },
                    login = login,
                )
            }
            assertFailsWith<IllegalStateException> { run("--password", "--username", "admin") }
            assertEquals(0, passwordReads)
            assertEquals(0, issuances)
            assertFalse(SystemCoroutineFileSystem.exists(path))
            assertEquals(0, run("--stdin", "--username", "admin"))
            assertEquals(1, passwordReads)
            assertEquals(1, issuances)
            assertEquals(PartialClientConfig(BackendUrl, IssuedToken), ClientConfigStore.load(path))
        }
    }

    test("interactive password choice never uses a normal prompt for the password") {
        val prompts = mutableListOf<String>()
        val terminal = CliLoginTerminal(
            isInteractive = { true },
            prompt = { label ->
                prompts += label
                if (prompts.size == 1) "p" else "admin"
            },
            readHiddenPassword = { "hidden-secret" },
        )
        val target = CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Test")
        val result = CliCloudLogin(
            terminal = terminal,
            browserLogin = { _, _, _ -> fail("Browser chosen unexpectedly") },
            passwordLogin = { _, user, password, received, _ ->
                assertEquals("admin", user)
                assertEquals("hidden-secret", password)
                assertEquals(target, received)
                IssuedToken
            },
        ).login(BackendUrl, target)
        assertEquals(IssuedToken, result)
        assertEquals(2, prompts.size)
        assertEquals("Username:", prompts.last())
    }

    test("browser launch failures keep OS details and allow manual approval without echoing the URL in the diagnostic") {
        val url = "$BackendUrl/auth/device?user_code=ABCD-EFGH"
        val output = mutableListOf<String>()
        presentCliBrowserApproval(url, "ABCD-EFGH", output::add) { requested ->
            assertEquals(url, requested)
            OpenExternalUrlResult.Failed("System URL opener exited with status 7: $requested")
        }
        assertContains(output.first(), url)
        val warning = output.last()
        assertContains(warning, "exited with status 7")
        assertContains(warning, "use the code above")
        assertFalse(url in warning || "ABCD-EFGH" in warning)
    }

    test("desktop fallback report retains backend and nested causes without printing the old credential") {
        val output = mutableListOf<String>()
        reportCliRelogin(
            IllegalStateException("HTTP 401 requestId=desktop-7", IllegalArgumentException("device-expired: old-secret")),
            "old-secret",
            output::add,
        )
        val diagnostic = output.single()
        assertContains(diagnostic, "starting sign-in again")
        assertContains(diagnostic, "HTTP 401 requestId=desktop-7")
        assertContains(diagnostic, "device-expired")
        assertFalse("old-secret" in diagnostic)
    }

    test("desktop launcher reports an opener failure without exposing a private loopback ticket") {
        val ticket = "fixture-private-desktop-ticket"
        val url = "http://127.0.0.1:47321/_kodex/connect?ticket=$ticket"
        val openerFailure = IllegalStateException("System URL opener exited with status 5 for $url ($ticket)")
        val failure = assertFailsWith<IllegalStateException> {
            openPrivateDesktopUrl(url, "Could not open desktop sign-in.") { throw openerFailure }
        }
        assertSame(openerFailure, failure.cause)
        val diagnostic = failure.cliDiagnostic()
        assertContains(diagnostic, "exited with status 5")
        assertContains(diagnostic, "127.0.0.1:47321")
        assertFalse(ticket in diagnostic)
    }

    test("app and web reject an explicit token without launching Connect or modifying auth.yml") {
        withLoginSandbox { sandbox ->
            val fs = SystemCoroutineFileSystem
            val path = Path(sandbox, "auth.yml")
            val explicitToken = "bad-explicit-token"
            ClientConfigStore.save(path, "https://saved.example.test", "saved-token")
            val before = fs.readBytes(path)
            for (name in listOf("app", "web")) {
                val errors = mutableListOf<String>()
                val exit = parseLoginCommand(listOf(name, "--backend-url", BackendUrl, "--token", explicitToken)) { command, _ ->
                    val target = command.backend.asHttpTarget()
                    runCliSafely({}, errors::add) {
                        serveDesktopFrontendWithLogin(
                            target, sandbox, env = { null },
                            openConfigured = {
                                assertEquals(CloudBackendConfig(BackendUrl, explicitToken), it)
                                checkCloudBackendSessionResponse(401, TestCliProtocolVersion, it.token, "explicit-req") {
                                    """{"message":"Token was revoked: $explicitToken","cause":"device revoked by operator"}"""
                                }
                                fail("Authenticated with a rejected token")
                            },
                            openConnect = { _, _ -> fail("A rejected explicit token must not open Connect") },
                        )
                    }
                }
                assertEquals(1, exit)
                for (part in listOf("HTTP 401", "explicit-req", "Token was revoked", "device revoked by operator")) {
                    assertContains(errors.single(), part)
                }
                assertFalse(explicitToken in errors.single())
                assertContentEquals(before, fs.readBytes(path))
            }
        }
    }

    test("TUI only starts recovery for missing or rejected implicit credentials and saves only after preflight succeeds") {
        withLoginSandbox { sandbox ->
            val path = Path(sandbox, "auth.yml")
            val selectedTargets = mutableListOf<CloudDeviceLoginTarget>()
            val events = mutableListOf<String>()
            val unexpectedLogin = CliCloudLogin(
                terminal = CliLoginTerminal(isInteractive = { true }, prompt = { fail("Unexpected sign-in prompt") }),
                browserLogin = { _, _, _ -> fail("Unexpected browser authorization") },
            )
            val promptAnswers = ArrayDeque(listOf(BackendUrl, "", "", ""))
            val recovery = CliCloudLogin(
                terminal = CliLoginTerminal(
                    isInteractive = { true }, prompt = { promptAnswers.removeFirst() }, write = events::add,
                ),
                browserLogin = { url, target, _ ->
                    assertEquals(BackendUrl, url)
                    selectedTargets += target
                    events += "opening sign-in"
                    IssuedToken
                },
            )
            val missing = resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = recovery, preflight = { url, token ->
                assertEquals(BackendUrl, url)
                assertEquals(IssuedToken, token)
                assertFalse(SystemCoroutineFileSystem.exists(path))
            })
            assertEquals(CloudBackendConfig(BackendUrl, IssuedToken), missing)
            assertEquals(listOf("opening sign-in"), events)
            ClientConfigStore.save(path, BackendUrl, "old-token")
            var preflightCalls = 0
            val replaced = resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = recovery, preflight = { url, token ->
                assertEquals(BackendUrl, url)
                preflightCalls++
                if (token == "old-token") throw CloudBackendAuthenticationRequiredException(
                    "HTTP 401 requestId=tui-old: rejected old-token",
                    IllegalArgumentException("credential was revoked"),
                )
                assertEquals(IssuedToken, token)
                assertEquals(PartialClientConfig(BackendUrl, "old-token"), ClientConfigStore.load(path))
            })
            assertEquals(2, preflightCalls)
            assertEquals(missing, replaced)
            assertEquals(PartialClientConfig(BackendUrl, IssuedToken), ClientConfigStore.load(path))
            assertEquals("opening sign-in", events[2])
            assertContains(events[1], "HTTP 401 requestId=tui-old")
            assertContains(events[1], "credential was revoked")
            assertFalse("old-token" in events[1])

            val env = mapOf(KodexBackendUrlEnvironmentVariable to BackendUrl, KodexBackendTokenEnvironmentVariable to "env-token")
            assertEquals(
                CloudBackendConfig(BackendUrl, "env-token"),
                resolveTuiCloudBackendConfig(null, sandbox, env = env::get, login = unexpectedLogin, preflight = { _, token ->
                    assertEquals("env-token", token)
                }),
            )
            assertFailsWith<CloudBackendAuthenticationRequiredException> {
                resolveTuiCloudBackendConfig(CliBackendTarget(token = "explicit-token"), sandbox, env = { null }, login = unexpectedLogin, preflight = { _, token ->
                    assertEquals("explicit-token", token)
                    throw CloudBackendAuthenticationRequiredException("HTTP 401")
                })
            }
            assertFailsWith<IllegalStateException> {
                resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = unexpectedLogin, preflight = { _, _ -> error("Network failed.") })
            }
            assertFailsWith<CancellationException> {
                resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = unexpectedLogin, preflight = { _, _ -> throw CancellationException() })
            }
            ClientConfigStore.save(path, BackendUrl, "old-token")
            assertFailsWith<CloudBackendAuthenticationRequiredException> {
                resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = recovery, preflight = { _, _ ->
                    throw CloudBackendAuthenticationRequiredException("HTTP 401")
                })
            }
            assertEquals(PartialClientConfig(BackendUrl, "old-token"), ClientConfigStore.load(path))
            assertEquals(List(3) { CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex TUI") }, selectedTargets)
            assertTrue(promptAnswers.isEmpty())
        }
    }

    test("preflight distinguishes an explicit 401 or false session from network and protocol errors") {
        val rejected = assertFailsWith<CloudBackendAuthenticationRequiredException> {
            checkCloudBackendSessionResponse(401, TestCliProtocolVersion, credential = "fixture-secret", requestId = "req-1") {
                """{"error":"Token was revoked: fixture-secret","cookie":"sid=private-cookie; csrf=private-csrf"}"""
            }
        }
        val diagnostic = rejected.cliDiagnostic()
        for (detail in listOf("HTTP 401", "req-1", "Token was revoked")) assertContains(diagnostic, detail)
        assertFalse(listOf("fixture-secret", "private-cookie", "private-csrf").any { it in diagnostic })
        val sessionRejected = assertFailsWith<CloudBackendAuthenticationRequiredException> {
            checkCloudBackendSessionResponse(200, TestCliProtocolVersion) { """{"authenticated":false,"detail":"operator revoked access"}""" }
        }
        assertContains(sessionRejected.message.orEmpty(), "operator revoked access")
        for (status in listOf(302, 403, 426, 500)) {
            val failure = assertFailsWith<IllegalStateException> {
                checkCloudBackendSessionResponse(status, TestCliProtocolVersion) { """{"error":"Preflight detail for $status"}""" }
            }
            assertFalse(failure is CloudBackendAuthenticationRequiredException)
            assertContains(failure.message.orEmpty(), "HTTP $status")
            assertContains(failure.message.orEmpty(), "Preflight detail for $status")
        }
        for (body in listOf("{}", """{"authenticated":"false"}""")) {
            val failure = assertFailsWith<IllegalStateException> { checkCloudBackendSessionResponse(200, TestCliProtocolVersion) { body } }
            assertFalse(failure is CloudBackendAuthenticationRequiredException)
            assertContains(failure.message.orEmpty(), "boolean 'authenticated'")
        }
        val parserFailure = assertFailsWith<IllegalStateException> {
            checkCloudBackendSessionResponse(200, TestCliProtocolVersion) { """{"authenticated":true,"token":"private-data","unfinished":[}""" }
        }.cliDiagnostic()
        assertContains(parserFailure, "JsonDecodingException")
        assertFalse("private-data" in parserFailure)
        val mismatch = assertFailsWith<BackendPreflightProtocolMismatch> {
            checkCloudBackendSessionResponse(200, TestCliProtocolVersion) { """{"authenticated":true,"business_protocol":"incompatible-v42"}""" }
        }
        assertContains(mismatch.message.orEmpty(), "incompatible-v42")
        assertContains(mismatch.message.orEmpty(), TestCliProtocolVersion)
        checkCloudBackendSessionResponse(200, TestCliProtocolVersion) {
            """{"authenticated":true,"business_protocol":"$TestCliProtocolVersion"}"""
        }
    }

    test("preflight startup network error preserves the original cause and hides the request token") {
        val fixture = "private-bearer-test"
        val networkFailure = IllegalArgumentException("Name lookup failed while sending $fixture")
        val engine = MockEngine { throw networkFailure }
        val http = HttpClient(engine)
        try {
            val failure = assertFailsWith<IllegalStateException> {
                checkCloudBackendSession(http, BackendUrl, fixture, TestCliProtocolVersion)
            }
            assertSame(networkFailure, failure.cause)
            val diagnostic = failure.cliDiagnostic()
            assertContains(diagnostic, "Could not reach cloud backend at $BackendUrl")
            assertContains(diagnostic, "Name lookup failed")
            assertFalse(fixture in diagnostic)
        } finally {
            http.close()
            engine.close()
        }
    }

    test("daemon auto-mints for the exact environment, respects insecure loopback policy, and preserves daemon store") {
        withLoginSandbox { sandbox ->
            val path = Path(sandbox, "auth.yml")
            val messages = mutableListOf<Pair<String, Boolean>>()
            var issuances = 0
            val env = mutableMapOf(KodexAuthConfigEnvironmentVariable to path.toString())
            val login = CliCloudLogin(
                terminal = CliLoginTerminal(isInteractive = { false }),
                browserLogin = { url, target, allowInsecure ->
                    assertEquals("http://127.0.0.1:8443/base", url)
                    assertEquals(CloudDeviceLoginTarget(CloudDeviceLoginRole.Agent, "workstation-01", "workstation-01"), target)
                    assertTrue(allowInsecure)
                    issuances++
                    IssuedToken
                },
            )
            suspend fun register(vararg options: String, envId: String = "workstation-01"): Int = parseLoginCommand(
                listOf("daemon", "register", "--backend-url", "ws://127.0.0.1:8443/base/agent/v1/connect", "--env-id", envId) + options,
            ) { command, stdin ->
                executeCliDaemonCommand(command, stdin, { msg, err -> messages += msg to err }, env::get, login)
            }
            assertFailsWith<IllegalArgumentException> { register() }
            assertFailsWith<IllegalArgumentException> { register("--allow-insecure-local", envId = " workstation-01") }
            assertEquals(0, issuances)
            assertFalse(SystemCoroutineFileSystem.exists(path))
            assertEquals(0, register("--allow-insecure-local", "--reconnect-delay-ms", "2500"))
            assertEquals(0, register())  // permit insecure loopback only for this saved, identical target
            assertEquals(2, issuances)
            assertEquals(0, register("--token", "explicit-agent-token"))
            assertEquals(2, issuances)
            val loaded = ClientAgentConfigStore.load(path)
            assertEquals("explicit-agent-token", loaded.token)
            assertEquals(EnvironmentId("workstation-01"), loaded.environmentId)
            assertEquals("workstation-01", loaded.displayName)
            assertTrue(loaded.allowInsecureLoopback)
            assertEquals(2500L, loaded.reconnectDelayMillis)
            assertTrue(messages.none { (msg, _) -> IssuedToken in msg || "explicit-agent-token" in msg })
            assertContains(messages.last().first, "workstation-01")

            // Compatibility for unattended scripts that pass the agent token through the environment.
            env["KODEX_AGENT_TOKEN"] = "env-agent-token"
            env["KODEX_AGENT_NAME"] = "Environment-script workstation"
            SystemCoroutineFileSystem.delete(path, mustExist = true)
            assertEquals(0, register("--allow-insecure-local"))
            assertEquals("env-agent-token", ClientAgentConfigStore.load(path).token)
            assertEquals(2, issuances)
        }
    }
}

private suspend fun parseLoginCommand(
    args: List<String>,
    readStdin: suspend (StdinSpec) -> String = { fail("Unexpected stdin read") },
    execute: suspend (CliParseResult.ParsedCommand, String?) -> Int,
): Int =
    dispatchLocalCli(
        arguments = args,
        output = { message, _ -> fail("Unexpected parser output: $message") },
        readStdin = readStdin,
        execute = execute,
    )

private suspend fun withLoginSandbox(test: suspend (Path) -> Unit) {
    val sandbox = Path(SystemTemporaryDirectory, "kodex-cli-login-${Random.nextLong().toULong()}")
    val fs = SystemCoroutineFileSystem
    try {
        test(sandbox)
    } finally {
        if (fs.exists(sandbox)) {
            fs.list(sandbox).forEach { fs.delete(it, mustExist = false) }
            fs.delete(sandbox, mustExist = false)
        }
    }
}
