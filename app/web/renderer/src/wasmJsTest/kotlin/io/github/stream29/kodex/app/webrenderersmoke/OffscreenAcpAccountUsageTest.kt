@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaGroup
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.cli.accountusage.AcpAccountUsageContent
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val offscreenAcpAccountUsageTest by testSuite {
    val quota = AcpAccountUsageSnapshot(Instant.fromEpochMilliseconds(0), groups = listOf(
        AcpQuotaGroup("Gemini Models", "Shared quota", listOf(
            AcpQuotaBucket("short", "Short", remaining = AcpQuotaRemaining.Fraction(0.56)),
            AcpQuotaBucket("zero", "Empty", remaining = AcpQuotaRemaining.Fraction(0.0)),
            AcpQuotaBucket("count", "Requests", remaining = AcpQuotaRemaining.Count(2, 0.5)),
            AcpQuotaBucket("missing", "Missing", remaining = AcpQuotaRemaining.Unavailable),
        )),
    ))
    val cases = listOf(
        AcpAccountUsageState.Idle to "Usage has not been loaded yet.",
        AcpAccountUsageState.Loading() to "Loading usage…",
        AcpAccountUsageState.Loading(quota) to "Refreshing usage…",
        AcpAccountUsageState.Available(quota) to "Quota info unavailable",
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
        test("ACP quota state $index renders in browser semantics") { offscreenTest {
            val scene = OffscreenScene.create(width = 420, height = 640) {
                WithBrowserComponentRenderers { AcpAccountUsageContent(state, onRefresh = {}) }
            }
            try {
                fun text() = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                    .joinToString("\n") { it.text }
                if (expected != null) scene.settle { expected in text() }
                val rendered = text()
                if (expected == null) assertFalse("Account usage" in rendered)
                else assertTrue(expected in rendered, rendered)
                if (state == AcpAccountUsageState.Available(quota)) {
                    listOf("Short: 56% remaining", "Empty: 0% remaining (exhausted)", "Requests: 2 remaining (50%)",
                        "Missing: Quota info unavailable").forEach { assertTrue(it in rendered, rendered) }
                    assertFalse("Missing: 0%" in rendered)
                }
                assertFalse(0x00B7.toChar() in rendered)
            } finally { scene.close() }
        } }
    }
}
