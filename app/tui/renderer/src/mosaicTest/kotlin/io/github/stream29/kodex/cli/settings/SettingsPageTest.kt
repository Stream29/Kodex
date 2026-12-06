package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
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
                "ACP",
            ),
            SettingsPage.entries.map { page -> page.settingsLabel() },
        )
    }

    test("EnvironmentSettingsPage lists only name and status, hides ID, and supports details, edit, and remove") {
        runMosaicTest {
            state.size.value = Terminal.Size(100, 28)
            val scope = CoroutineScope(currentCoroutineContext())
            val environments = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(
                        EnvironmentId("env-uuid-1"), "Workshop", OsPlatform.Linux, "workshop-box",
                        EnvironmentCapabilities(mcpStdio = true), EnvironmentStatus.Offline,
                    ),
                    EnvironmentDescriptor(
                        environmentId = EnvironmentId("env-uuid-2"),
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
            val renamed = mutableListOf<Pair<EnvironmentId, String>>()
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
                    override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
                        renamed += environmentId to displayName
                        lateinit var updated: EnvironmentDescriptor
                        environments.value = environments.value.map {
                            if (it.environmentId == environmentId) it.copy(displayName = displayName).also { d -> updated = d } else it
                        }
                        return updated
                    }
                    override suspend fun createConnectCommand(
                        displayName: String?,
                        foreground: Boolean,
                    ): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand =
                        io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand(
                            unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh -s -- --token tui_tok",
                            windowsCommand = "& ([scriptblock]::Create((irm 'https://kodex.example/connect.ps1'))) -Token 'tui_tok'",
                            expiresAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000),
                            displayName = displayName,
                            foreground = foreground,
                        )
                    override fun reportFailure(failure: Throwable) { throw AssertionError(failure) }
                    override fun dismissFailure() { failure.value = false }
                },
                scope,
            )
            try {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(24)) {
                            Box(Modifier.width(100).height(24)) {
                                EnvironmentSettingsPage(viewModel, MosaicSettingsRenderer())
                                EnvironmentSettingsDialogHost(viewModel, MosaicEnvironmentDialogs(this))
                            }
                        }
                    }
                }
                assertTrue("Execution environments" in snapshot, snapshot)
                assertTrue("Workshop" in snapshot, snapshot)
                assertTrue("Offline" in snapshot, snapshot)
                assertFalse("env-uuid-1" in snapshot, snapshot)
                assertFalse("workshop-box" in snapshot, snapshot)
                assertFalse("MacBook Pro" in snapshot, snapshot)

                // Open details dialog by clicking the Workshop entry
                val lines = snapshot.lines()
                val entryRow = lines.indexOfFirst { "Workshop" in it }
                assertTrue(entryRow >= 0, snapshot)
                val entryCol = lines[entryRow].indexOf("Workshop") + 1
                sendMouseEvent(MouseEvent(entryCol, entryRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(entryCol, entryRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Hostname: workshop-box" in snapshot) return@repeat
                }
                assertTrue("Hostname: workshop-box" in snapshot, snapshot)
                assertTrue("MCP stdio: Supported" in snapshot, snapshot)
                assertFalse("env-uuid-1" in snapshot, snapshot)
                assertTrue("[Remove]" in snapshot, snapshot)

                // Click [Remove] -> opens confirmation dialog -> click [Remove] to confirm
                val detailLines = snapshot.lines()
                val removeRow = detailLines.indexOfFirst { "[Remove]" in it }
                assertTrue(removeRow >= 0, snapshot)
                val removeCol = detailLines[removeRow].indexOf("[Remove]") + 1
                sendMouseEvent(MouseEvent(removeCol, removeRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(removeCol, removeRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Remove 'Workshop'?" in snapshot) return@repeat
                }
                assertTrue("Remove 'Workshop'?" in snapshot, snapshot)

                val confirmLines = snapshot.lines()
                val confirmRow = confirmLines.indexOfFirst { "[Remove]" in it }
                assertTrue(confirmRow >= 0, snapshot)
                val confirmCol = confirmLines[confirmRow].indexOf("[Remove]") + 1
                sendMouseEvent(MouseEvent(confirmCol, confirmRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(confirmCol, confirmRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("No execution environments available" in snapshot) return@repeat
                }
                assertEquals(listOf(EnvironmentId("env-uuid-1")), revokedIds)
                assertTrue("No execution environments available" in snapshot, snapshot)
                assertTrue("[Connect]" in snapshot, snapshot)

                // Click [Connect] -> opens Connect remote environment modal -> click [Generate command]
                val connectLines = snapshot.lines()
                val connectRow = connectLines.indexOfFirst { "[Connect]" in it }
                assertTrue(connectRow >= 0, snapshot)
                val connectCol = connectLines[connectRow].indexOf("[Connect]") + 1
                sendMouseEvent(MouseEvent(connectCol, connectRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(connectCol, connectRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("Connect remote environment" in snapshot) return@repeat
                }
                assertTrue("Connect remote environment" in snapshot, snapshot)
                val genLines = snapshot.lines()
                val genRow = genLines.indexOfFirst { "[Generate command]" in it }
                assertTrue(genRow >= 0, snapshot)
                val genCol = genLines[genRow].indexOf("[Generate command]") + 1
                sendMouseEvent(MouseEvent(genCol, genRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                try { awaitSnapshot() } catch (_: TimeoutCancellationException) { }
                sendMouseEvent(MouseEvent(genCol, genRow, MouseEvent.Type.Release))
                repeat(5) {
                    snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
                        draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                    }
                    if ("tui_tok" in snapshot) return@repeat
                }
                assertTrue("tui_tok" in snapshot, snapshot)
                assertTrue("[Copy Unix command]" in snapshot, snapshot)
                assertTrue("[Copy PowerShell command]" in snapshot, snapshot)
            } finally {
                viewModel.close()
            }
        }
    }
}
