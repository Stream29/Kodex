@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.*
import io.github.stream29.kodex.app.contextsourcesettings.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesState
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.openai.accountusage.CodexAccountTokenUsage
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredits
import kotlin.test.*
import kotlin.time.Instant

val settingsPanelsPureTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("MCP status projection exhaustive truth table across enabled x authentication x connection") {
        val authStates = listOf(
            McpAuthenticationState.NotConfigured,
            McpAuthenticationState.LoginRequired,
            McpAuthenticationState.ReauthorizationRequired,
            McpAuthenticationState.Authorizing,
            McpAuthenticationState.Authorized,
            McpAuthenticationState.Refreshing,
            McpAuthenticationState.Failed("token rejected"),
        )
        val connections: List<McpClientState?> = listOf(
            null,
            McpClientState.AuthenticationBlocked,
            McpClientState.Initializing,
            McpClientState.Connecting,
            McpClientState.Healthy,
            McpClientState.Closed,
        ) + McpClientFailureReason.entries.map { McpClientState.Failed(it, "diag-$it") }

        for (enabled in listOf(false, true)) {
            for (auth in authStates) {
                val authBlocks = auth != McpAuthenticationState.NotConfigured && auth != McpAuthenticationState.Authorized
                for (conn in connections) {
                    val managed = McpManagedServerState(
                        serverName = "srv",
                        transport = McpTransportKind.StreamableHttp,
                        enabled = enabled,
                        authentication = auth,
                        connection = conn,
                        toolCount = 5,
                    )
                    val projected = managed.asMcpServerSettingsState()
                    val expected = when {
                        !enabled -> McpServerSettingsStatus.Disabled
                        authBlocks || conn == McpClientState.AuthenticationBlocked ->
                            McpServerSettingsStatus.AuthenticationBlocked(auth, (conn as? McpClientState.Failed)?.diagnostic)
                        conn == McpClientState.Initializing -> McpServerSettingsStatus.Initializing
                        conn == null || conn == McpClientState.Connecting -> McpServerSettingsStatus.Connecting
                        conn == McpClientState.Healthy -> McpServerSettingsStatus.Healthy(5)
                        conn is McpClientState.Failed -> McpServerSettingsStatus.Failed(conn.reason, conn.diagnostic)
                        conn == McpClientState.Closed -> McpServerSettingsStatus.Closed
                        else -> error("Unhandled case")
                    }
                    assertEquals(expected, projected.status, "enabled=$enabled auth=$auth conn=$conn")
                }
            }
        }
    }

    test("AccountUsageState flags across usage and credit variants") {
        val credit = CodexRateLimitResetCredit("c1", null, null)
        val snapWithCredits = usageSnapshotWith(count = 1L, credits = listOf(credit))
        val snapCountOnly = usageSnapshotWith(count = 2L, credits = null)
        val snapEmpty = usageSnapshotWith(count = 0L, credits = emptyList())

        val cases = listOf(
            SettingsAccountUsageState.Unavailable to Triple(false, false, false),
            SettingsAccountUsageState.Loading() to Triple(true, false, false),
            SettingsAccountUsageState.Loading(snapWithCredits) to Triple(true, false, false),
            SettingsAccountUsageState.Redeeming(snapWithCredits) to Triple(true, false, false),
            SettingsAccountUsageState.Failed("err") to Triple(true, true, false),
            SettingsAccountUsageState.Failed("err", snapWithCredits) to Triple(true, true, false),
            SettingsAccountUsageState.Available(snapWithCredits) to Triple(true, true, true),
            SettingsAccountUsageState.Available(snapCountOnly) to Triple(true, true, true),
            SettingsAccountUsageState.Available(snapEmpty) to Triple(true, true, false),
            SettingsAccountUsageState.Available(usageSnapshotWith(null, listOf(credit))) to Triple(true, true, true),
            SettingsAccountUsageState.Available(usageSnapshotWith(0L, listOf(credit))) to Triple(true, true, true),
            SettingsAccountUsageState.Available(usageSnapshotWith(null, null)) to Triple(true, true, false),
        )
        for ((usage, expectedOpen) in cases) {
            val openState = AccountUsageState(usage)
            assertEquals(expectedOpen, Triple(openState.actionsVisible, openState.refreshEnabled, openState.resetEnabled), "open $usage")
        }
    }

    test("Application Preferences pairs every new-line key with its submit key") {
        // Every NewLineKey maps to a distinct SubmitKey whose inverse returns the exact NewLineKey.
        assertEquals(NewLineKey.entries.size, SubmitKey.entries.size)
        for (newLine in NewLineKey.entries) {
            val submit = newLine.submitKey
            assertEquals(newLine, submit.newLineKey, "round-trip for $newLine")
            assertEquals(submit, ApplicationPreferencesState(28, 24, newLine).submitKey)
        }
        assertEquals(SubmitKey.Enter, NewLineKey.ShiftEnter.submitKey)
        assertEquals(SubmitKey.CtrlEnter, NewLineKey.Enter.submitKey)
    }
}

private fun usageSnapshotWith(count: Long?, credits: List<CodexRateLimitResetCredit>?) = CodexAccountUsageSnapshot(
    rateLimits = emptyList(),
    resetCredits = CodexRateLimitResetCredits(count, credits),
    tokenUsage = CodexAccountTokenUsage(lifetimeTokens = 100L),
    fetchedAt = Instant.parse("2026-10-02T00:00:00Z"),
)
