package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

val cliCommandsTest by testSuite {
    test("empty argv prints local help without dispatching a command") {
        val messages = mutableListOf<String>()
        val exit = dispatchCli(emptyList(), { message, error ->
            assertFalse(error)
            messages += message
        }, forward = { fail("Local help made a request") }) { fail("Help executed a command") }
        assertEquals(0, exit)
        assertContains(messages.single(), "kodex tool list")
    }

    test("UI, config and daemon verbs still dispatch locally with parsed options") {
        suspend fun run(vararg args: String, check: (KodexLeafCommand) -> Unit) {
            val status = dispatchCli(args.toList(), { text, _ -> fail(text) }, forward = { fail("Not local: $it") }) {
                check(it)
                17
            }
            assertEquals(17, status)
        }
        run("tui", "--backend-url", "HTTPS://LOCAL.EXAMPLE:443/edge/") {
            assertEquals("https://local.example/edge", assertIs<TuiCommand>(it).backend.resolve()?.backendUrl)
        }
        run("web") { assertIs<WebCommand>(it) }
        run("app", "--engine", "system") { assertEquals(CliAppEngine.System, assertIs<AppCommand>(it).engine) }
        run("config", "login") { assertIs<ConfigLoginCommand>(it) }
        run("config", "status") { assertIs<ConfigStatusCommand>(it) }
        run("config", "logout") { assertIs<ConfigLogoutCommand>(it) }
        run("daemon", "register") { assertIs<DaemonRegisterCommand>(it) }
        run("daemon", "run") { assertIs<DaemonRunCommand>(it) }
        run("daemon", "enroll", "--backend-url", "https://example.test", "--token", "enroll", "--foreground") {
            assertTrue(assertIs<DaemonEnrollCommand>(it).foreground)
        }
    }
}
