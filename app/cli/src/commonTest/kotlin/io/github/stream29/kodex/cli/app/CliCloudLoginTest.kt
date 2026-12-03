package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.KodexDaemonConfigEnvironmentVariable
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

private const val BackendUrl = "https://kodex.example.com/base"
private const val IssuedToken = "issued-secret-token"

val cliCloudLoginTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("config login prompts for a URL, defaults to browser, and reuses the saved URL for renewal") {
        withLoginSandbox { sandbox ->
            val fs = SystemCoroutineFileSystem
            val path = Path(sandbox, "client-override.yml")
            val env = mapOf(KodexClientConfigEnvironmentVariable to path.toString())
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
                assertEquals(0, parseLoginCommand(listOf("config", "login")) {
                    executeCliConfigCommand(
                        assertIs<ConfigLoginCommand>(it),
                        env = env::get,
                        defaultHome = { fail("KODEX_CLIENT_CONFIG must take precedence") },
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
            val path = Path(sandbox, "client.yml")
            val secret = "  significant whitespace  "
            var passwordReads = 0
            var issuances = 0
            val login = CliCloudLogin(
                terminal = CliLoginTerminal(
                    isInteractive = { false },
                    prompt = { fail("Non-interactive password sign-in must not prompt") },
                    readHiddenPassword = { fail("Non-interactive password sign-in must not read a console") },
                    readStdinPassword = { passwordReads++; secret },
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
            ) {
                executeCliConfigCommand(
                    assertIs<ConfigLoginCommand>(it),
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
            assertEquals(0, run("--password-stdin", "--username", "admin"))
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
            readStdinPassword = { fail("Interactive password login must not use stdin mode") },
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

    test("TUI only starts recovery for missing or rejected implicit credentials and saves only after preflight succeeds") {
        withLoginSandbox { sandbox ->
            val path = Path(sandbox, "client.yml")
            val selectedTargets = mutableListOf<CloudDeviceLoginTarget>()
            val unexpectedLogin = CliCloudLogin(
                terminal = CliLoginTerminal(isInteractive = { true }, prompt = { fail("Unexpected sign-in prompt") }),
                browserLogin = { _, _, _ -> fail("Unexpected browser authorization") },
            )
            val promptAnswers = ArrayDeque(listOf(BackendUrl, "", "", ""))
            val recovery = CliCloudLogin(
                terminal = CliLoginTerminal(isInteractive = { true }, prompt = { promptAnswers.removeFirst() }),
                browserLogin = { url, target, _ ->
                    assertEquals(BackendUrl, url)
                    selectedTargets += target
                    IssuedToken
                },
            )
            val missing = resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = recovery, preflight = { url, token ->
                assertEquals(BackendUrl, url)
                assertEquals(IssuedToken, token)
                assertFalse(SystemCoroutineFileSystem.exists(path))
            })
            assertEquals(CloudBackendConfig(BackendUrl, IssuedToken), missing)
            ClientConfigStore.save(path, BackendUrl, "old-token")
            var preflightCalls = 0
            val replaced = resolveTuiCloudBackendConfig(null, sandbox, env = { null }, login = recovery, preflight = { url, token ->
                assertEquals(BackendUrl, url)
                preflightCalls++
                if (token == "old-token") throw CloudBackendAuthenticationRequiredException("HTTP 401")
                assertEquals(IssuedToken, token)
                assertEquals(PartialClientConfig(BackendUrl, "old-token"), ClientConfigStore.load(path))
            })
            assertEquals(2, preflightCalls)
            assertEquals(missing, replaced)
            assertEquals(PartialClientConfig(BackendUrl, IssuedToken), ClientConfigStore.load(path))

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
        assertFailsWith<CloudBackendAuthenticationRequiredException> {
            checkCloudBackendSessionResponse(401) { fail("Must not read an unauthorized body") }
        }
        assertFailsWith<CloudBackendAuthenticationRequiredException> {
            checkCloudBackendSessionResponse(200) { """{"authenticated":false}""" }
        }
        for (status in listOf(302, 403, 426, 500)) {
            val failure = assertFailsWith<IllegalStateException> {
                checkCloudBackendSessionResponse(status) { fail("Must not read body for HTTP $status") }
            }
            assertFalse(failure is CloudBackendAuthenticationRequiredException)
        }
        for (body in listOf("invalid", "{}", """{"authenticated":"false"}""", """{"authenticated":true,"business_protocol":"incompatible"}""")) {
            val failure = assertFailsWith<IllegalStateException> { checkCloudBackendSessionResponse(200) { body } }
            assertFalse(failure is CloudBackendAuthenticationRequiredException)
        }
        checkCloudBackendSessionResponse(200) { """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol"}""" }
    }

    test("daemon auto-mints for the exact environment, respects insecure loopback policy, and preserves daemon store") {
        withLoginSandbox { sandbox ->
            val path = Path(sandbox, "daemon.yml")
            val messages = mutableListOf<Pair<String, Boolean>>()
            var issuances = 0
            val env = mutableMapOf(KodexDaemonConfigEnvironmentVariable to path.toString())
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
            ) {
                executeCliDaemonCommand(assertIs<DaemonRegisterCommand>(it), { msg, err -> messages += msg to err }, env::get, login)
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

private suspend fun parseLoginCommand(args: List<String>, execute: suspend (KodexLeafCommand) -> Int): Int =
    dispatchCli(
        arguments = args,
        output = { message, _ -> fail("Unexpected parser output: $message") },
        withMcpDomains = { _, _ -> fail("Unexpected MCP lookup") },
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
