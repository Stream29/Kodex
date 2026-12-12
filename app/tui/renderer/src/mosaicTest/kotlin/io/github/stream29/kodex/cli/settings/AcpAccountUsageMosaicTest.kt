@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaGroup
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.accountusage.AcpAccountUsageContent
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val acpAccountUsageMosaicTest by testSuite {
    val quota = AcpAccountUsageSnapshot(Instant.fromEpochMilliseconds(0), groups = listOf(
        AcpQuotaGroup("Gemini Models", buckets = listOf(
            AcpQuotaBucket("short", "Short", remaining = AcpQuotaRemaining.Fraction(0.0)),
            AcpQuotaBucket("count", "Requests", remaining = AcpQuotaRemaining.Count(2, 0.5)),
            AcpQuotaBucket("missing", "Missing", remaining = AcpQuotaRemaining.Unavailable),
        )),
    ))
    val cases = listOf(
        AcpAccountUsageState.Idle to "Usage has not been loaded yet.",
        AcpAccountUsageState.Loading() to "Loading usage…",
        AcpAccountUsageState.Loading(quota) to "Refreshing usage…",
        AcpAccountUsageState.Available(quota) to "Missing: Quota info unavailable",
        AcpAccountUsageState.Available(quota.copy(groups = emptyList())) to "No quota groups reported.",
        AcpAccountUsageState.Failed("Upstream HTTP 502") to "Upstream HTTP 502",
        AcpAccountUsageState.Failed("Cached after failure", quota) to "Cached after failure",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline) to "Connect it to view usage.",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline, previous = quota) to "Showing last known usage.",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.NotAuthenticated, "Login expired") to "Login expired",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedCliVersion) to "Upgrade agy to",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedProfileArgs) to "custom agy profile",
        AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient) to null,
    )
    cases.forEachIndexed { index, (state, expected) ->
        test("ACP quota state $index renders in Mosaic at 72 columns") {
            runMosaicTest {
                val rendered = setContentAndSnapshot {
                    Box(Modifier.width(72)) {
                        WithMosaicComponentRenderers { AcpAccountUsageContent(state, onRefresh = {}) }
                    }
                }
                if (expected == null) assertFalse("Account usage" in rendered)
                else assertTrue(expected in rendered, rendered)
                if (state == AcpAccountUsageState.Available(quota)) {
                    assertTrue("Short: 0% remaining (exhausted)" in rendered, rendered)
                    assertTrue("Requests: 2 remaining (50%)" in rendered, rendered)
                    assertFalse("Missing: 0%" in rendered)
                }
                assertFalse(0x00B7.toChar() in rendered)
            }
        }
    }
}
