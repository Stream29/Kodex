package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.collectAsState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture as startRpcFrontendFixture
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.TurnState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val WorkspaceSyncStatusBarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("unsynced status bar keeps last confirmed workspace, blocks directory picker, retries, and clears on synced") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val syncState = MutableStateFlow<AgentWorkspaceSyncState>(
                AgentWorkspaceSyncState.Unsynced(
                    detail = "Workspace refresh failed (Busy, request req-42).",
                    errorCode = "BUSY",
                    requestId = "req-42",
                ),
            )
            var retryCalls = 0
            var browseCalls = 0
            val agent = object : AgentViewModel by real {
                override val workspaceSyncState: StateFlow<AgentWorkspaceSyncState> = syncState
                override fun retryWorkspaceSync() {
                    retryCalls += 1
                    syncState.value = AgentWorkspaceSyncState.Refreshing
                }
            }
            val descriptor = testEnvironmentDescriptor()
            val confirmedDirectory = "/workspace/confirmed"
            val settings = real.settings.value.let { it.copy(cwd = it.cwd.copy(path = confirmedDirectory)) }
            val columns = 90
            val workspaceLabel = "[${workspaceButtonLabel("MacBook Pro", confirmedDirectory, columns)}]"

            runMosaicTest {
                val unsyncedSnapshot = setContentAndSnapshot {
                    val currentSync = agent.workspaceSyncState.collectAsState().value
                    WithMosaicComponentRenderers {
                        AgentRuntimeStatusContent(
                            viewModel = agent,
                            state = AgentStateSnapshot.AssistantFinal,
                            turnState = TurnState.NotActive,
                            settings = settings,
                            metrics = AgentStatusMetrics(128L, null, null),
                            renderer = MosaicAgentStatusRenderer(
                                columns = columns,
                                dropdowns = RuntimeConfigurationDropdowns.remember(agent),
                                workspaceSyncState = currentSync,
                                onRetryWorkspaceSync = agent::retryWorkspaceSync,
                            ),
                            onBrowseWorkingDirectory = { browseCalls += 1 },
                            onOpenSettings = {},
                            environmentId = "macbook",
                            environment = descriptor,
                        )
                    }
                }

                assertTrue(workspaceLabel in unsyncedSnapshot, unsyncedSnapshot)
                assertTrue("Workspace unsynced (BUSY, req-42)" in unsyncedSnapshot, unsyncedSnapshot)
                assertTrue("[Retry]" in unsyncedSnapshot, unsyncedSnapshot)
                assertEquals(
                    agentRuntimeStatusBarRows(
                        columns = columns,
                        state = AgentStateSnapshot.AssistantFinal,
                        turnState = TurnState.NotActive,
                        settings = settings,
                        metrics = AgentStatusMetrics(128L, null, null),
                        environmentId = "macbook",
                        environment = descriptor,
                        workspaceSyncState = syncState.value,
                    ),
                    unsyncedSnapshot.lines().size,
                    unsyncedSnapshot,
                )

                // Clicking the workspace button while unsynced must not open the directory picker.
                clickText(unsyncedSnapshot, workspaceLabel)
                assertEquals(0, browseCalls, unsyncedSnapshot)

                // Activating Retry invokes retryWorkspaceSync() and moves to Refreshing.
                clickText(unsyncedSnapshot, "[Retry]")
                val refreshingSnapshot = snapshotContaining("Syncing workspace...")
                assertEquals(1, retryCalls)
                assertTrue(workspaceLabel in refreshingSnapshot, refreshingSnapshot)
                assertFalse("[Retry]" in refreshingSnapshot, refreshingSnapshot)
                assertFalse("Workspace unsynced" in refreshingSnapshot, refreshingSnapshot)
                assertEquals(
                    agentRuntimeStatusBarRows(
                        columns = columns,
                        state = AgentStateSnapshot.AssistantFinal,
                        turnState = TurnState.NotActive,
                        settings = settings,
                        metrics = AgentStatusMetrics(128L, null, null),
                        environmentId = "macbook",
                        environment = descriptor,
                        workspaceSyncState = AgentWorkspaceSyncState.Refreshing,
                    ),
                    refreshingSnapshot.lines().size,
                    refreshingSnapshot,
                )

                // Clicking workspace while refreshing still must not open the directory picker.
                clickText(refreshingSnapshot, workspaceLabel)
                assertEquals(0, browseCalls)
                assertEquals(1, retryCalls)

                // Transitioning back to Synced clears the warning and re-enables directory browsing.
                syncState.value = AgentWorkspaceSyncState.Synced
                val syncedSnapshot = snapshotMatching {
                    "Syncing workspace..." !in it && "Workspace unsynced" !in it
                }
                assertTrue(workspaceLabel in syncedSnapshot, syncedSnapshot)
                assertFalse("[Retry]" in syncedSnapshot, syncedSnapshot)
                assertEquals(
                    agentRuntimeStatusBarRows(
                        columns = columns,
                        state = AgentStateSnapshot.AssistantFinal,
                        turnState = TurnState.NotActive,
                        settings = settings,
                        metrics = AgentStatusMetrics(128L, null, null),
                        environmentId = "macbook",
                        environment = descriptor,
                        workspaceSyncState = AgentWorkspaceSyncState.Synced,
                    ),
                    syncedSnapshot.lines().size,
                    syncedSnapshot,
                )

                clickText(syncedSnapshot, workspaceLabel)
                assertEquals(1, browseCalls)
            }
        } finally {
            fixture.closeAndJoin()
        }
    }

    test("status bar preserves row measurement parity across widths and unsynced diagnostic variants") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val agent = requireNotNull(fixture.create().rootAgent.value)
            val descriptor = testEnvironmentDescriptor()
            val settings = agent.settings.value.let { it.copy(cwd = it.cwd.copy(path = "/workspace/project")) }
            val syncStates = listOf(
                AgentWorkspaceSyncState.Synced,
                AgentWorkspaceSyncState.Refreshing,
                AgentWorkspaceSyncState.Unsynced(detail = "Workspace change notifications stopped."),
                AgentWorkspaceSyncState.Unsynced(
                    detail = "Workspace refresh failed (Transient).",
                    errorCode = "TRANSIENT",
                ),
                AgentWorkspaceSyncState.Unsynced(
                    detail = "Workspace refresh failed (Busy, request req-777).",
                    errorCode = "BUSY",
                    requestId = "req-777",
                ),
            )
            for (syncState in syncStates) {
                for (columns in listOf(40, 60, 80, 120)) {
                    runMosaicTest {
                        val snapshot = setContentAndSnapshot {
                            WithMosaicComponentRenderers {
                                AgentRuntimeStatusContent(
                                    viewModel = agent,
                                    state = AgentStateSnapshot.AssistantFinal,
                                    turnState = TurnState.NotActive,
                                    settings = settings,
                                    metrics = AgentStatusMetrics(256L, null, null),
                                    renderer = MosaicAgentStatusRenderer(
                                        columns = columns,
                                        dropdowns = RuntimeConfigurationDropdowns.remember(agent),
                                        workspaceSyncState = syncState,
                                    ),
                                    onBrowseWorkingDirectory = {},
                                    onOpenSettings = {},
                                    environmentId = "macbook",
                                    environment = descriptor,
                                )
                            }
                        }
                        assertEquals(
                            agentRuntimeStatusBarRows(
                                columns = columns,
                                state = AgentStateSnapshot.AssistantFinal,
                                turnState = TurnState.NotActive,
                                settings = settings,
                                metrics = AgentStatusMetrics(256L, null, null),
                                environmentId = "macbook",
                                environment = descriptor,
                                workspaceSyncState = syncState,
                            ),
                            snapshot.lines().size,
                            "Row count parity failed for columns=$columns syncState=$syncState:\n$snapshot",
                        )
                        assertTrue(snapshot.lines().all { it.length <= columns - 1 }, snapshot)
                        assertTrue(snapshot.lines().first().endsWith("[Settings]"), snapshot)
                    }
                }
            }
        } finally {
            fixture.closeAndJoin()
        }
    }

    test("AgentRuntimeScreen isolates unsynced workspace state while keeping composer and settings interactive") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val descriptor = testEnvironmentDescriptor()
            val workspaceState = MutableStateFlow<AgentCwd?>(
                AgentCwd("macbook", "/workspace/confirmed"),
            )
            val environmentIdState = MutableStateFlow("macbook")
            val environmentState = MutableStateFlow<EnvironmentDescriptor?>(descriptor)
            val syncState = MutableStateFlow<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced)
            var retryCalls = 0
            var browseCalls = 0
            var settingsCalls = 0
            val agent = object : AgentViewModel by real {
                override val workspace: StateFlow<AgentCwd?> = workspaceState
                override val environmentId: StateFlow<String> = environmentIdState
                override val environment: StateFlow<EnvironmentDescriptor?> = environmentState
                override val workspaceSyncState: StateFlow<AgentWorkspaceSyncState> = syncState
                override fun retryWorkspaceSync() {
                    retryCalls += 1
                    syncState.value = AgentWorkspaceSyncState.Refreshing
                }
            }

            runMosaicTest {
                val focus = FocusRequester()
                val initial = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(100).height(24)) {
                            AgentRuntimeScreen(
                                viewModel = agent,
                                columns = 100,
                                rows = 24,
                                newLineKey = NewLineKey.ShiftEnter,
                                dropdowns = RuntimeConfigurationDropdowns.remember(agent),
                                onOpenHistoryEntryContextMenu = { _, _, _, _, _ -> },
                                onBrowseWorkingDirectory = { browseCalls += 1 },
                                onOpenSettings = { settingsCalls += 1 },
                                composerFocusRequester = focus,
                            )
                        }
                    }
                }
                val confirmedLabel = "[MacBook Pro: /workspace/confirmed]"
                assertTrue(confirmedLabel in initial, initial)
                assertFalse("Workspace unsynced" in initial, initial)

                // Inject an unsynced workspace state: last confirmed workspace stays visible, picker is blocked,
                // composer typing and Settings remain fully interactive.
                syncState.value = AgentWorkspaceSyncState.Unsynced(
                    detail = "Workspace refresh failed (Busy, request req-99).",
                    errorCode = "BUSY",
                    requestId = "req-99",
                )
                val unsynced = snapshotContaining("Workspace unsynced (BUSY, req-99)")
                assertTrue(confirmedLabel in unsynced, unsynced)
                assertTrue("[Retry]" in unsynced, unsynced)

                clickText(unsynced, confirmedLabel)
                assertEquals(0, browseCalls, unsynced)

                // Composer and Settings stay interactive while workspace is unsynced.
                assertTrue(focus.requestFocus())
                sendKeyEvent(KeyboardEvent('h'.code))
                sendKeyEvent(KeyboardEvent('i'.code))
                val typed = snapshotContaining("> hi")
                assertEquals("hi", agent.composer.state.value.text)
                clickText(typed, "[Settings]")
                assertEquals(1, settingsCalls)

                // Clicking Retry triggers recovery without allowing duplicate clicks during Refreshing.
                clickText(typed, "[Retry]")
                val refreshing = snapshotContaining("Syncing workspace...")
                assertEquals(1, retryCalls)
                assertFalse("[Retry]" in refreshing, refreshing)
                assertTrue(confirmedLabel in refreshing, refreshing)

                // Recovery succeeds with updated confirmed workspace and clears warning.
                workspaceState.value = AgentCwd("macbook", "/workspace/recovered")
                syncState.value = AgentWorkspaceSyncState.Synced
                val recoveredLabel = "[MacBook Pro: /workspace/recovered]"
                val recovered = snapshotMatching {
                    recoveredLabel in it && "Syncing workspace..." !in it && "Workspace unsynced" !in it
                }
                assertFalse("[Retry]" in recovered, recovered)
                clickText(recovered, recoveredLabel)
                assertEquals(1, browseCalls)
            }
        } finally {
            fixture.closeAndJoin()
        }
    }
}

private fun testEnvironmentDescriptor(): EnvironmentDescriptor = EnvironmentDescriptor(
    environmentId = EnvironmentId("macbook"),
    displayName = "MacBook Pro",
    osPlatform = OsPlatform.Macos,
    hostname = "mac.local",
    capabilities = EnvironmentCapabilities(),
    status = EnvironmentStatus.Online,
)

private suspend fun TestMosaic<String>.clickText(snapshot: String, label: String) {
    val lines = snapshot.lines()
    val row = lines.indexOfFirst { label in it }
    assertTrue(row >= 0, "Could not find $label in:\n$snapshot")
    val column = lines[row].indexOf(label) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
    try {
        awaitSnapshot(100.milliseconds)
    } catch (_: TimeoutCancellationException) {
    }
}

private suspend fun TestMosaic<String>.snapshotContaining(text: String): String =
    snapshotMatching { text in it }

private suspend fun TestMosaic<String>.snapshotMatching(predicate: (String) -> Boolean): String =
    withTimeout(5.seconds) {
        var snapshot = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        while (!predicate(snapshot)) {
            snapshot = try {
                awaitSnapshot(100.milliseconds)
            } catch (_: TimeoutCancellationException) {
                draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            }
            if (!predicate(snapshot)) delay(10)
        }
        snapshot
    }
