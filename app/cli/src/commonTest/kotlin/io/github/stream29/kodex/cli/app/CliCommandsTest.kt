package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.cli.contract.StdinSpec
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

internal const val TestCliProtocolVersion = "fixture-cli-version"

internal val offlineCli = CliRemote(
    TestCliProtocolVersion,
    env = { null },
    resolveBackend = { throw MissingCloudBackendConfigurationException("Offline fixture") },
    newHttpClient = { fail("Offline CLI opened HTTP") },
)

internal suspend fun dispatchLocalCli(
    arguments: List<String>,
    output: (String, Boolean) -> Unit,
    readStdin: suspend (StdinSpec) -> String = { fail("Command unexpectedly read stdin") },
    execute: suspend (CliParseResult.ParsedCommand, String?) -> Int,
): Int = dispatchCli(arguments, output, offlineCli, readStdin, execute = execute)

val cliCommandsTest by testSuite {
    test("bare and explicit root help are identical and explain offline MCP discovery") {
        suspend fun help(args: List<String>): String {
            val messages = mutableListOf<String>()
            val exit = dispatchLocalCli(args, { text, stderr ->
                assertFalse(stderr)
                messages += text
            }) { _, _ -> fail("Help executed a command") }
            assertEquals(0, exit)
            return messages.single()
        }
        val root = help(emptyList())
        assertEquals(root, help(listOf("--help")))
        assertContains(root, "MCP Servers")
        assertContains(root, "offline")
        for (args in listOf(
            listOf("launcher", "--help"), listOf("config", "--help"), listOf("config", "login", "--help"),
            listOf("daemon", "--help"), listOf("daemon", "register", "--help"),
            listOf("agent", "--help"), listOf("agent", "commit", "--stdin", "--help"),
        )) {
            assertContains(help(args), args.first())
        }
    }

    test("invalid local invocations fail with Clikt usage before touching stdin or transport") {
        for (args in listOf(
            listOf("web", "--token=temporary-token"),
            listOf("app", "--token=temporary-token"),
            listOf("config", "login", "--stdin"),
            listOf("daemon", "register", "--stdin"),
        )) {
            val messages = mutableListOf<String>()
            val remote = CliRemote(TestCliProtocolVersion, { null }, resolveBackend = { fail("Local usage contacted backend") })
            val exit = dispatchCli(args, { text, error ->
                assertTrue(error)
                messages += text
            }, remote, readStdin = { fail("Invalid arguments consumed stdin") }) { _, _ ->
                fail("Invalid local command executed")
            }
            assertEquals(2, exit)
            assertFalse("temporary-token" in messages.single())
        }
    }

    test("UI, config and daemon dispatch locally; root backend options reach TUI") {
        suspend fun run(id: CliCommandId, vararg args: String, check: (CliParseResult.ParsedCommand) -> Unit = {}) {
            val status = dispatchLocalCli(args.toList(), { text, _ -> fail(text) }) { command, stdin ->
                assertEquals(id, command.staticId)
                assertNull(stdin)
                check(command)
                17
            }
            assertEquals(17, status)
        }
        run(CliCommandId.Tui, "--backend-url", "HTTPS://LOCAL.EXAMPLE:443/edge/", "tui") {
            assertEquals("https://local.example/edge", it.backend.asHttpTarget()?.backendUrl)
        }
        run(CliCommandId.Web, "web")
        run(CliCommandId.App, "app", "--engine", "system") { assertEquals("system", it.arguments.option("--engine")) }
        run(CliCommandId.ConfigLogin, "config", "login")
        run(CliCommandId.ConfigStatus, "config", "status")
        run(CliCommandId.ConfigLogout, "config", "logout")
        run(CliCommandId.DaemonRegister, "daemon", "register")
        run(CliCommandId.DaemonRun, "daemon", "run")
        run(CliCommandId.DaemonEnroll, "daemon", "enroll", "--backend-url", "https://example.test", "--token", "enroll", "--foreground") {
            assertTrue(it.arguments.flag("--foreground"))
        }
    }

    test("local login and registration pass an explicit empty secret stdin through dispatch") {
        for (args in listOf(listOf("config", "login"), listOf("daemon", "register"))) {
            var reads = 0
            val code = dispatchLocalCli(args + listOf("--stdin", "--username", "admin"), { text, _ -> fail(text) }, {
                assertEquals(StdinSpec(64 * 1024, secret = true), it)
                reads++
                ""
            }) { _, stdin ->
                assertEquals("", stdin)
                0
            }
            assertEquals(0, code)
            assertEquals(1, reads)
        }
    }

    test("stdin uses the specified bound and disables echo only for a secret on a terminal") {
        for (secret in listOf(false, true)) for (tty in listOf(false, true)) {
            val steps = mutableListOf<String>()
            val input = readCliStdinWithMode(StdinSpec(12, secret), tty, { limit, isTty ->
                assertEquals(12, limit)
                assertEquals(tty, isTty)
                steps += "read"
                ""
            }) { read ->
                steps += "hide"
                read().also { steps += "restore" }
            }
            assertEquals("", input)
            assertEquals(if (secret && tty) listOf("hide", "read", "restore") else listOf("read"), steps)
        }
    }
}
