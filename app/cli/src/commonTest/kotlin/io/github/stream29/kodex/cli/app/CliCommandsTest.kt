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

    test("config and daemon group help stays local and succeeds without a configured backend") {
        val groups = mapOf("config" to listOf("login", "status", "logout"), "daemon" to listOf("register", "enroll", "run"))
        for ((group, verbs) in groups) {
            for (help in listOf(emptyList(), listOf("--help"), listOf("-h"))) {
                val messages = mutableListOf<String>()
                val exit = dispatchCli(listOf(group) + help, { message, error ->
                    assertFalse(error)
                    messages += message
                }, forward = { fail("Local help made a request: $it") }) { fail("Help executed a command") }
                assertEquals(0, exit)
                assertContains(messages.single(), group)
                verbs.forEach { assertContains(messages.single(), it) }
            }
        }
    }

    test("app and web require an explicit backend URL with an explicit token before launching") {
        for (name in listOf("app", "web")) {
            val token = "fixture-explicit-token"
            val messages = mutableListOf<String>()
            val exit = dispatchCli(listOf(name, "--token=$token"), { message, error ->
                assertTrue(error)
                messages += message
            }, forward = { fail("Invalid local arguments were forwarded") }) { fail("An incomplete explicit target launched") }
            assertTrue(exit != 0)
            assertContains(messages.single(), "--token requires --backend-url")
            assertFalse(token in messages.single())
        }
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
