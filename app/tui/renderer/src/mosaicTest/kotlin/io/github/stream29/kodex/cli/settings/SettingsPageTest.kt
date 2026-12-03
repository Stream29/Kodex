package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDependencies
import io.github.stream29.kodex.app.environmentsettings.createEnvironmentSettingsViewModel
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val settingsPageTest by testSuite {
    test("navigationOrderAndLabelsAreStable") {
        assertEquals(
            listOf(
                "General",
                "Environments",
                "Context sources",
                "OpenAI",
                "Access / Security",
                "MCP",
                "Hooks",
                "Current session",
                "New session",
            ),
            SettingsPage.entries.map { page -> page.settingsLabel() },
        )
    }

    test("EnvironmentSettingsPage retains offline and revoked inventory and can revoke a daemon named local") {
        runMosaicTest {
            state.size.value = Terminal.Size(100, 28)
            val scope = CoroutineScope(currentCoroutineContext())
            val environments = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(
                        EnvironmentId("local"), "Workshop", OsPlatform.Linux, "workshop-box",
                        EnvironmentCapabilities(), EnvironmentStatus.Offline,
                    ),
                    EnvironmentDescriptor(
                        environmentId = EnvironmentId("macbook"),
                        displayName = "MacBook Pro",
                        osPlatform = OsPlatform.Macos,
                        hostname = "mac.local",
                        capabilities = EnvironmentCapabilities(),
                        status = EnvironmentStatus.Revoked,
                        lastHeartbeatEpochMillis = 10_000L,
                    ),
                ),
            )
            val failure = MutableStateFlow(false)
            val revokedIds = mutableListOf<EnvironmentId>()
            val viewModel = createEnvironmentSettingsViewModel(
                object : EnvironmentSettingsDependencies {
                    override val environments = environments
                    override val operationFailure = failure
                    override suspend fun revoke(environmentId: EnvironmentId): Boolean {
                        revokedIds += environmentId
                        environments.value = environments.value.map {
                            if (it.environmentId == environmentId) it.copy(status = EnvironmentStatus.Revoked) else it
                        }
                        return true
                    }
                    override fun reportFailure(failure: Throwable) { throw AssertionError(failure) }
                    override fun dismissFailure() { failure.value = false }
                },
                scope,
            )
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(24)) {
                            EnvironmentSettingsPage(viewModel, MosaicSettingsRenderer())
                        }
                    }
                }
                assertTrue("Execution environments" in snapshot, snapshot)
                assertTrue("Workshop (local) · Offline" in snapshot, snapshot)
                assertTrue("MacBook Pro (macbook) · Revoked" in snapshot, snapshot)
                assertTrue("macOS · mac.local · Heartbeat: 1970-01-01T00:00:10Z" in snapshot, snapshot)
                assertEquals(1, Regex("""\[Revoke]""").findAll(snapshot).count(), snapshot)

                val lines = snapshot.lines()
                val revokeRow = lines.indexOfFirst { "[Revoke]" in it }
                assertTrue(revokeRow >= 0, snapshot)
                val revokeCol = lines[revokeRow].indexOf("[Revoke]") + 1
                sendMouseEvent(MouseEvent(revokeCol, revokeRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(revokeCol, revokeRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Workshop (local) · Revoked" in snapshot) return@repeat
                }
                assertEquals(listOf(EnvironmentId("local")), revokedIds)
                assertTrue("Workshop (local) · Revoked" in snapshot, snapshot)
                assertFalse("[Revoke]" in snapshot, snapshot)
            } finally {
                viewModel.close()
            }
        }
    }
}
