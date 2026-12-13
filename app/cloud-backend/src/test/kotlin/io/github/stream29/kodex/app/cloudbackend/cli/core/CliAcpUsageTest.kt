@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.ktor.http.HttpStatusCode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

val cliAcpUsageTest by testSuite {
    test("usage selects the correct backend read or refresh and preserves full JSON for every outcome") {
        val calls = mutableListOf<String>()
        var state: AcpAccountUsageState = AcpAccountUsageState.Idle
        val backend = object : CliCoreBackend by FakeCliCoreBackend() {
            override suspend fun getAcpClientAccountUsage(id: String): AcpAccountUsageState {
                if (id == "missing-bare") rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)
                if (id != "agy-1") rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND, "Profile '$id' is missing.")
                calls += "read:$id"
                return state
            }
            override suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?) {
                calls += "refresh:$id:$maxAgeSeconds"
            }
        }
        val engine = createCliCoreEngine(backend)
        suspend fun usage(vararg args: String): CliResult.Text = assertIs(
            engine.execute(operatorContext(listOf("acp", "client", "usage") + args)),
        )
        fun assertResult(exit: Int, result: CliResult.Text) {
            assertEquals(exit, result.exitCode)
            assertEquals(state, CliJson.decodeFromString(AcpAccountUsageState.serializer(), result.body))
        }
        assertResult(0, usage("agy-1", "--cached"))
        assertEquals(listOf("read:agy-1"), calls)
        calls.clear()
        val snapshot = AcpAccountUsageSnapshot(Instant.fromEpochMilliseconds(0), groups = emptyList())
        state = AcpAccountUsageState.Available(snapshot)
        val operator = usage("agy-1")
        assertResult(0, operator)
        assertEquals(listOf("refresh:agy-1:null", "read:agy-1"), calls)
        calls.clear()
        val agent = assertIs<CliResult.Text>(
            engine.execute(agentContext(FakeCliCoreBackend.SampleHost, listOf("acp", "client", "usage", "agy-1"))),
        )
        assertEquals(operator, agent)
        assertEquals(listOf("refresh:agy-1:null", "read:agy-1"), calls)
        calls.clear()
        state = AcpAccountUsageState.Failed("HTTP 502 from quota endpoint", snapshot)
        assertResult(1, usage("agy-1", "--max-age", "60"))
        assertEquals(listOf("refresh:agy-1:60", "read:agy-1"), calls)
        calls.clear()
        state = AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline)
        assertResult(1, usage("agy-1", "--cached"))
        calls.clear()
        assertEquals(2, usage("agy-1", "--cached", "--max-age", "60").exitCode)
        assertEquals(2, usage("agy-1", "--max-age=-1").exitCode)
        assertEquals(2, usage("agy-1", "--max-age", "1.5").exitCode)
        assertEquals(2, usage(" ").exitCode)
        val missing = usage("missing", "--cached")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(1, missing.exitCode)
        assertTrue("ACP_CLIENT_NOT_FOUND (HTTP 404)" in missing.body && "'missing'" in missing.body, missing.body)
        val missingBare = usage("missing-bare", "--cached")
        assertEquals(HttpStatusCode.NotFound, missingBare.status)
        assertEquals(1, missingBare.exitCode)
        assertTrue("ACP_CLIENT_NOT_FOUND (HTTP 404)" in missingBare.body && "'missing-bare'" in missingBare.body, missingBare.body)
        assertTrue(calls.isEmpty())
    }
}
