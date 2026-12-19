package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs

val localCliContractTest by testSuite {
    test("only bootstrap commands accept login options") {
        for (prefix in listOf(listOf("config", "login"), listOf("daemon", "register"))) {
            val parsed = assertIs<LocalCliParseResult.ParsedCommand>(LocalCliContract.parse(prefix + listOf("--username=user", "--file=a:b")))
            assertEquals("a:b", parsed.command.arguments.option("--file"))
            assertIs<LocalCliParseResult.UsageError>(LocalCliContract.parse(prefix + "--file=x"))
        }
        for (prefix in listOf(listOf("tui"), listOf("daemon", "run"))) {
            for (flag in listOf("--backend-url=https://example.org", "--token=x")) {
                assertIs<LocalCliParseResult.UsageError>(LocalCliContract.parse(prefix + flag))
            }
        }
    }
    test("root options never resolve credentials or start HTTP; offline help is local") {
        var resolutions = 0
        val remote = CliRemote("1", { null }, resolveBackend = { resolutions++; error("offline") })
        for (args in listOf(listOf("--token=x"), listOf("--backend-url", "staging"), listOf("-"), listOf("-h", "more"))) {
            assertEquals(2, dispatchCli(args, { _, _ -> }, remote) { error("local") })
        }
        assertEquals(0, resolutions)
        var help = ""
        assertEquals(0, dispatchCli(emptyList(), { text, _ -> help = text }, remote) { error("local") })
        assertContains(help, "offline")
        assertEquals(1, resolutions)
    }
    test("root help uses one backend call; initial 426 hands off to the launcher") {
        withContext(Dispatchers.Default) {
            var calls = 0
            var retries = 0
            val remote = CliRemote("1", { null }, resolveBackend = { CloudBackendConfig("https://example.org", "token") },
                newHttpClient = {
                    HttpClient(MockEngine {
                        calls++
                        if (calls == 1) respond("MCP Servers:", headers = headersOf(CliWireProtocol.ExitCodeHeader, "0"))
                        else respond("", status = HttpStatusCode.UpgradeRequired)
                    })
                })
            var help = ""
            assertEquals(0, dispatchCli(listOf("-h"), { text, _ -> help += text }, remote) { error("local") })
            assertEquals("MCP Servers:", help)
            val recovery = CliLauncherRecovery(listOf("--help"), { if (it == "KODEX_LAUNCHER_BIN") "/bin/kodex" else null }) { _, _, env ->
                retries++
                assertEquals("1", env["KODEX_LAUNCHER_RETRIED"])
                assertEquals("https://example.org", env["KODEX_LAUNCHER_RETRY_BACKEND_URL"])
                0
            }
            withContext(recovery) { dispatchCli(listOf("--help"), { _, _ -> }, remote) { error("local") } }
            assertEquals(2, calls)
            assertEquals(1, retries)
        }
    }
}
