@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class AcpAccountUsageModelsTest {
    @Test
    fun eligibilityUsesTheExecutableBasenameAndExactIsolationFlags() {
        val supported = AcpUsageEligibility.SupportedAgyCli
        listOf("agy", "AGY.exe", "/opt/a b/agy", "C:\\Agy\\agy.cmd", "agy.bat").forEach {
            assertEquals(supported, classifyAcpUsageEligibility(it, listOf("acp")))
        }
        assertEquals(AcpUsageEligibility.Unsupported(AcpAccountUsageUnavailableReason.UnsupportedClient),
            classifyAcpUsageEligibility("/bin/not-agy", emptyList()))
        val isolated = AcpUsageEligibility.Unsupported(AcpAccountUsageUnavailableReason.UnsupportedProfileArgs)
        listOf("--app-data-dir", "--app_data_dir", "--gemini-dir", "--gemini_dir", "--cli_dir_name",
            "--cloud_code_endpoint", "--use_stubby_auth").forEach { flag ->
            assertEquals(isolated, classifyAcpUsageEligibility("agy", listOf("acp", flag, "custom")))
            assertEquals(isolated, classifyAcpUsageEligibility("agy", listOf("$flag=custom")))
            assertEquals(supported, classifyAcpUsageEligibility("agy", listOf("$flag-other")))
        }
    }

    @Test
    fun snapshotsAndBalancesRejectInvalidStates() {
        val snapshot = AcpAccountUsageSnapshot(Instant.fromEpochMilliseconds(0), groups = emptyList())
        AcpAccountUsageUnavailableReason.entries.forEach { reason ->
            if (reason == AcpAccountUsageUnavailableReason.EnvironmentOffline) {
                assertEquals(snapshot, AcpAccountUsageState.Unavailable(reason, previous = snapshot).snapshotOrNull())
            } else {
                assertFailsWith<IllegalArgumentException> { AcpAccountUsageState.Unavailable(reason, previous = snapshot) }
            }
        }
        listOf(-0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertFailsWith<IllegalArgumentException> { AcpQuotaRemaining.Fraction(it) }
            assertFailsWith<IllegalArgumentException> { AcpQuotaRemaining.Count(1, it) }
        }
        assertFailsWith<IllegalArgumentException> { AcpQuotaRemaining.Count(-1) }
        assertFailsWith<IllegalArgumentException> { AcpAccountUsageState.Failed(" ") }
        assertEquals(0.0, AcpQuotaRemaining.Fraction(0.0).remainingFraction)
        assertEquals(0L, AcpQuotaRemaining.Count(0).remainingAmount)
        assertTrue(AcpQuotaRemaining.Unavailable != (AcpQuotaRemaining.Fraction(0.0) as AcpQuotaRemaining))
    }
}
