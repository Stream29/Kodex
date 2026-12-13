package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryPresentation
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

val historyEntryContextMenuTest by testSuite {
    test("the runtime host routes Revert and Fork from a bullet note beside a pending terminal") {
        val fixture = SessionViewModelTestFixture.create(this)
        try {
            val tab = fixture.persistedSession("Mailbox")
            val real = requireNotNull(tab.rootAgent.value)
            val note = object : MessageCommitHistoryItemViewModel {
                override val commitIndex = 19
                override val message = "Open note\nStill working"
                override val workItemCount = 0
                override val elapsed = Duration.ZERO
                override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Leaf)
                override fun toggle() = error("A leaf must not toggle")
            }
            val window = object : HistoryItemWindow {
                override val generation = 4L
                override val size = 1
                override val hasOlder = false
                override val hasNewer = false
                override fun peek(index: Int) = get(index)
                override fun get(index: Int) = listOf(note)[index]
            }
            val terminal = PendingSpawnTerminalAwait(
                "spawn", arguments = SpawnTerminalArguments("printf ok", "Check output", timeout = 10),
                terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = Instant.fromEpochSeconds(100), timeoutAt = Instant.fromEpochSeconds(110),
            )
            val agent = object : AgentViewModel by real {
                override val coreSync = MutableStateFlow<AgentCoreSyncState>(AgentCoreSyncState.Ready)
                override val lifecycle = MutableStateFlow<AgentLifecycleState>(AgentLifecycleState.Open)
                override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
                override val history = object : AgentHistoryViewModel by real.history {
                    override val historyItems = MutableStateFlow<HistoryItemWindow>(window)
                    override val presentation = MutableStateFlow(HistoryPresentation(window, streaming = null))
                    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
                    override val pendingTools = MutableStateFlow<List<PendingRecord>>(listOf(terminal))
                    override fun contains(generation: Long, storageIndex: Int) =
                        generation == window.generation && storageIndex == note.commitIndex
                }
            }
            var opening by mutableStateOf<ApplicationHistoryMenuOpening?>(null)
            var selection by mutableStateOf<Pair<String, ApplicationHistoryMenuOpening>?>(null)
            var opened = 0
            runMosaicTest {
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        TuiPopupHost(Modifier.width(82).height(24)) {
                            AgentRuntimeScreen(
                                agent, 82, 24, NewLineKey.ShiftEnter, RuntimeConfigurationDropdowns.remember(agent),
                                onOpenHistoryEntryContextMenu = { generation, index, item, anchor, point ->
                                    opened++
                                    opening = ApplicationHistoryMenuOpening(
                                        tab, agent, generation, index, item, MosaicHistoryMenuPlacement(anchor, point),
                                    )
                                },
                                onBrowseWorkingDirectory = {}, onOpenSettings = {},
                            )
                            ApplicationHistoryMenuContent(
                                opening, tab, agent, MosaicApplicationMenuRenderer(this),
                                onDismiss = { opening = null },
                                onRevert = { selection = "revert" to it; opening = null },
                                onFork = { selection = "fork" to it; opening = null },
                                onRevertAndEdit = { _, _ -> error("A progress note is not an editable user message") },
                            )
                        }
                    }
                }
                val screen = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                assertTrue("\n• Open note\n  Still working\n" in screen, screen)
                assertFalse("(0 actions)" in screen, screen)
                assertTrue("> Check output" in screen, screen)
                var historyScreen = screen
                for ((moveDown, action) in listOf("revert", "fork").withIndex()) {
                    val row = historyScreen.lines().indexOfFirst { it == "• Open note" }
                    assertTrue(row >= 0, historyScreen)
                    sendMouseEvent(MouseEvent(1, row, MouseEvent.Type.Press, MouseEvent.Button.Right))
                    sendMouseEvent(MouseEvent(1, row, MouseEvent.Type.Release))
                    val menu = awaitSnapshotContaining("Fork from here") {
                        "Selecting $action: opened=$opened, current=${opening?.storageIndex}"
                    }
                    assertTrue("Revert to here" in menu, menu)
                    assertFalse("Revert and edit" in menu, menu)
                    repeat(moveDown) {
                        sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
                        awaitSnapshot()
                    }
                    sendKeyEvent(KeyboardEvent(13))
                    historyScreen = awaitSnapshotContaining("\n• Open note\n  Still working\n")
                    val (selectedAction, target) = checkNotNull(selection)
                    assertEquals(action, selectedAction)
                    assertEquals(window.generation, target.generation)
                    assertEquals(note.commitIndex, target.storageIndex)
                    assertSame(note, target.item)
                }
            }
        } finally {
            fixture.close()
        }
    }

    test("menuUsesDirectionalNamesAndRoutesRevert") {
        val result = selectHistoryEntryMenuItem(moveDown = 0)

        assertTrue("[Revert to here]" in result.snapshot, result.snapshot)
        assertTrue("[Fork from here]" in result.snapshot, result.snapshot)
        assertFalse("through here" in result.snapshot, result.snapshot)
        assertFalse("Revert and edit" in result.snapshot, result.snapshot)
        assertEquals("revert", result.selection)
    }

    test("menuRoutesForkFromTheSelectedEntry") {
        val result = selectHistoryEntryMenuItem(moveDown = 1)

        assertEquals("fork", result.selection)
    }

    test("editableUserMenuAddsThirdActionWithoutMovingRevertOrFork") {
        val result = selectHistoryEntryMenuItem(moveDown = 2, editable = true)
        assertEquals("edit", result.selection)
        assertTrue(result.snapshot.indexOf("Revert to here") < result.snapshot.indexOf("Fork from here"))
        assertTrue(result.snapshot.indexOf("Fork from here") < result.snapshot.indexOf("Revert and edit"))
    }

}

private suspend fun selectHistoryEntryMenuItem(
    moveDown: Int,
    editable: Boolean = false,
): HistoryEntryMenuSelection {
    var selection by mutableStateOf("none")
    var menuSnapshot = ""

    runMosaicTest {
        setContentAndSnapshot {
            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
            val anchor = rememberTuiPopupAnchor()
            TuiPopupHost(modifier = Modifier.width(48).height(6)) {
                Column(modifier = Modifier.width(48).height(6)) {
                    Text("history entry", modifier = Modifier.tuiPopupAnchor(anchor))
                    Text("")
                    Text("")
                    Text("")
                    Text("selection=$selection")
                }
                HistoryEntryContextMenuPopup(
                    anchor = anchor,
                    clickPosition = null,
                    onDismiss = {},
                    onRevert = { selection = "revert" },
                    onFork = { selection = "fork" },
                    onRevertAndEdit = if (editable) ({ selection = "edit" }) else null,
                )
            }
        }
        }
        menuSnapshot = awaitSnapshotContaining("Fork from here")
        repeat(moveDown) {
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            awaitSnapshot()
        }
        sendKeyEvent(KeyboardEvent(codepoint = 13))
        awaitSnapshotContaining("selection=${listOf("revert", "fork", "edit")[moveDown]}")
    }

    return HistoryEntryMenuSelection(menuSnapshot, selection)
}

private data class HistoryEntryMenuSelection(
    val snapshot: String,
    val selection: String,
)

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String, diagnostics: () -> String = { "" }): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, "${diagnostics()}\n$latest")
    return latest
}
