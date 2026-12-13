package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import kotlinx.coroutines.withContext
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

val cliLauncherRecoveryTest by testSuite {
    test("read-only HTTP 426 preflight requests one forced launcher handoff with original arguments") {
        val failure = assertFailsWith<BackendPreflightProtocolMismatch> {
            checkCloudBackendSessionResponse(426, TestCliProtocolVersion) { """{"error":"Server requires v-next."}""" }
        }
        assertContains(failure.message.orEmpty(), "Server requires v-next.")
        val args = listOf("config", "login", "--token", "fixture token")
        val env = mutableMapOf("KODEX_LAUNCHER_BIN" to "/test/.local/bin/kodex")
        val handoffReached = IllegalStateException("test process boundary")
        var calls = 0
        val recovery = CliLauncherRecovery(args, env::get) { launcher, actualArgs, overrides ->
            assertEquals("/test/.local/bin/kodex", launcher)
            assertEquals(args, actualArgs)
            assertEquals("1", overrides["KODEX_LAUNCHER_FORCE_UPDATE"])
            assertEquals("1", overrides["KODEX_LAUNCHER_RETRIED"])
            assertEquals("https://backend.example/base", overrides["KODEX_LAUNCHER_RETRY_BACKEND_URL"])
            calls++
            env["KODEX_LAUNCHER_RETRIED"] = "1"
            throw handoffReached
        }
        withContext(recovery) {
            assertSame(handoffReached, assertFailsWith<IllegalStateException> {
                withLauncherPreflight("https://backend.example/base") { throw failure }
            })
            assertSame(failure, assertFailsWith<BackendPreflightProtocolMismatch> {
                withLauncherPreflight("https://backend.example/base") { throw failure }
            })
        }
        assertEquals(1, calls)
    }

    test("standalone, opted-out, invalid launcher paths and other failures never trigger recovery") {
        val env = mutableMapOf<String, String>()
        val recovery = CliLauncherRecovery(emptyList(), env::get) { _, _, _ -> fail("Unsafe handoff") }
        assertNull(recovery.retry("https://backend.example"))
        env["KODEX_LAUNCHER_BIN"] = "relative/kodex"
        assertNull(recovery.retry("https://backend.example"))
        env["KODEX_LAUNCHER_BIN"] = "/test/kodex"
        env["KODEX_NO_AUTO_UPDATE"] = "1"
        assertNull(recovery.retry("https://backend.example"))
        env.remove("KODEX_NO_AUTO_UPDATE")
        withContext(recovery) {
            assertFailsWith<CloudBackendAuthenticationRequiredException> {
                withLauncherPreflight("https://backend.example") {
                    checkCloudBackendSessionResponse(401, TestCliProtocolVersion) { "" }
                }
            }
        }
    }
}
