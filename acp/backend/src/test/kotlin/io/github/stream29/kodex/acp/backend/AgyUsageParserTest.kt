@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.acp.contract.toRemainingPercentRounded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class AgyUsageParserTest {
    private val now = Instant.parse("2026-12-12T00:00:00Z")
    private fun parse(text: String, code: Int = 0) =
        parseAgyUsageShellOutput(AcpShellCommandResult(code, text), "agy", now)

    @Test
    fun representativeAgy1530QuotaGroupsPreserveRemainingAndAbsoluteReset() {
        val output = """{
          "status":"SUCCESS","conversation_id":"ignored","response":"ignored",
          "command":{"name":"usage","data":{"description":"Account quota","groups":[
            {"name":"Gemini Models","buckets":[
              {"id":"g1","name":"Window 1","remaining_fraction":0.556,"reset_time":"2026-12-12T04:00:00Z"},
              {"id":"g2","name":"Window 2","remaining_fraction":0.822}
            ]},
            {"name":"Claude and GPT models","buckets":[
              {"id":"c1","name":"Window 1","remaining_fraction":0.812},
              {"id":"c2","name":"Window 2","remaining_fraction":0.623}
            ]}
          ]}}
        }"""
        val snapshot = assertIs<AgyUsageParseOutcome.Parsed>(parse(output)).snapshot
        assertEquals(now, snapshot.fetchedAt)
        assertEquals(2, snapshot.groups.size)
        val buckets = snapshot.groups.flatMap { it.buckets }
        assertEquals(listOf(56, 82, 81, 62), buckets.map {
            assertIs<AcpQuotaRemaining.Fraction>(it.remaining).remainingFraction.toRemainingPercentRounded()
        })
        assertEquals(Instant.parse("2026-12-12T04:00:00Z"), buckets.first().resetsAt)
    }

    @Test
    fun missingBalancesAndCountAreDistinctAndOptionalResetIsNullable() {
        val snapshot = assertIs<AgyUsageParseOutcome.Parsed>(parse(envelope(
            """{"id":"a","name":"No quota","reset_time":" "},
               {"id":"b","name":"Count","remaining_amount":0,"reset_time":null},
               {"id":"c","name":"Count and ratio","remaining_amount":7,"remaining_fraction":1.0000001},
               {"id":"d","name":"Ratio","remaining_fraction":-0.0000001}""",
        ))).snapshot
        val buckets = snapshot.groups.single().buckets
        assertEquals(listOf(AcpQuotaRemaining.Unavailable, AcpQuotaRemaining.Count(0),
            AcpQuotaRemaining.Count(7, 1.0), AcpQuotaRemaining.Fraction(0.0)), buckets.map { it.remaining })
        buckets.forEach { assertNull(it.resetsAt) }
        for (field in listOf("\"remaining_amount\":-1", "\"remaining_fraction\":1.1", "\"reset_time\":\"yesterday\"")) {
            assertIs<AgyUsageParseOutcome.Failed>(parse(envelope("""{"id":"x","name":"Quota",$field}""")))
        }
    }

    @Test
    fun noiseAllowsOnlyOneValidUsageEnvelope() {
        val json = envelope("")
        assertIs<AgyUsageParseOutcome.Parsed>(parse("message from zshenv\n$json\nfinished"))
        assertIs<AgyUsageParseOutcome.Failed>(parse("$json\n$json"))
        assertIs<AgyUsageParseOutcome.Failed>(parse("unexpected output\n{broken"))
        assertIs<AgyUsageParseOutcome.Failed>(parse("""{"command":{"name":"usage","data":{}}}"""))
        assertIs<AgyUsageParseOutcome.Failed>(parse(json.replace("\"usage\"", "\"login\"")))
    }

    @Test
    fun failuresKeepUsefulDiagnosticsButNeverEchoCredentials() {
        listOf("Error: Please sign in to view account usage", "No account quota for GEMINI_API_KEY=fixture-secret").forEach {
            val error = assertIs<AgyUsageParseOutcome.NotAuthenticated>(parse(it, 1))
            assertFalse("fixture-secret" in error.message)
        }
        listOf("unknown command usage", "flag provided but not defined: -json", "Usage of agy:\n  acp    Start ACP").forEach {
            assertIs<AgyUsageParseOutcome.UnsupportedCliVersion>(parse(it, 2))
        }
        val status = "HTTP 502"
        val exitCode = 127
        val failed = assertIs<AgyUsageParseOutcome.Failed>(parse("Bad gateway ($status)\napi_key=fixture-secret", exitCode))
        assertTrue(exitCode.toString() in failed.message && status in failed.message)
        assertFalse("fixture-secret" in failed.message)
        for (result in listOf(
            AcpShellCommandResult(null, "api_key=fixture-secret", timedOut = true),
            AcpShellCommandResult(0, "api_key=fixture-secret", outputTruncated = true),
        )) {
            val rejected = assertIs<AgyUsageParseOutcome.Failed>(parseAgyUsageShellOutput(result, "agy", now))
            assertFalse("fixture-secret" in rejected.message)
        }
    }

    private fun envelope(buckets: String): String =
        """{"command":{"name":"usage","data":{"groups":[{"name":"Gemini","buckets":[$buckets]}]}}}"""
}
