package io.github.stream29.kodex.cli.sessioncatalog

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
import com.jakewharton.mosaic.ui.unit.IntOffset
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupHost
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionCatalogContextMenuTest by testSuite {
    test("secondaryClickOpensMenuAndRoutesArchiveAndCompletionSeparately") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(4), name = "Active"),
            moveDown = 0,
            expectedSelection = "archive",
        ) {
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Release))
        }

        assertTrue("[Archive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("[Reopen" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("[Unarchive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=archive" in result.selectionSnapshot, result.selectionSnapshot)

        val completed = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(4), name = "Active"),
            moveDown = 1,
            expectedSelection = "complete-success",
        ) {
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Release))
        }
        assertTrue("selection=complete-success" in completed.selectionSnapshot, completed.selectionSnapshot)
    }

    test("shiftF10OpensMenuForArchivedCompletedRootAndRoutesUnarchiveAndReopenSeparately") {
        val archivedEntry = catalogRow(
            rootAgentId = AgentId(5),
            name = "Archived",
            lifecycle = SessionLifecycle.Archived(Instant.parse("2026-09-08T10:02:03Z")),
            completionStatus = AgentCompletionOutcome.Success,
        )
        val unarchived = selectSessionCatalogMenu(
            entry = archivedEntry,
            moveDown = 0,
            expectedSelection = "unarchive",
        ) {
            sendKeyEvent(
                KeyboardEvent(
                    codepoint = KeyboardEvent.F10,
                    modifiers = KeyboardEvent.ModifierShift,
                ),
            )
        }

        assertTrue("[Unarchive" in unarchived.menuSnapshot, unarchived.menuSnapshot)
        assertTrue("[Reopen" in unarchived.menuSnapshot, unarchived.menuSnapshot)
        assertTrue("Delete" in unarchived.menuSnapshot, unarchived.menuSnapshot)
        assertFalse("[Complete as successful" in unarchived.menuSnapshot, unarchived.menuSnapshot)
        assertTrue("selection=unarchive" in unarchived.selectionSnapshot, unarchived.selectionSnapshot)

        val reopened = selectSessionCatalogMenu(
            entry = archivedEntry,
            moveDown = 1,
            expectedSelection = "reopen",
        ) {
            sendKeyEvent(
                KeyboardEvent(
                    codepoint = KeyboardEvent.F10,
                    modifiers = KeyboardEvent.ModifierShift,
                ),
            )
        }
        assertTrue("selection=reopen" in reopened.selectionSnapshot, reopened.selectionSnapshot)
    }

    test("scheduledRootDisablesArchiveAndRoutesCompletion") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(
                rootAgentId = AgentId(7),
                name = "Scheduled",
                lifecycle = SessionLifecycle.Scheduled,
            ),
            moveDown = 0,
            expectedSelection = "complete-success",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("Archive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=complete-success" in result.selectionSnapshot, result.selectionSnapshot)
    }

    test("menuKeyRoutesDeleteThroughContextMenu") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(6), name = "Delete target"),
            jumpToEnd = true,
            expectedSelection = "delete",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("[Archive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=delete" in result.selectionSnapshot, result.selectionSnapshot)
    }
}

private suspend fun selectSessionCatalogMenu(
    entry: SessionCatalogRow,
    moveDown: Int = 0,
    jumpToEnd: Boolean = false,
    expectedSelection: String,
    openMenu: suspend TestMosaic<String>.() -> Unit,
): SessionCatalogMenuSelection {
    var menuAnchor by mutableStateOf<TuiPopupAnchor?>(null)
    var menuClickPosition by mutableStateOf<IntOffset?>(null)
    var selection by mutableStateOf("none")
    var menuSnapshot = ""
    var selectionSnapshot = ""

    runMosaicTest {
        setContentAndSnapshot {
            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
            TuiPopupHost(modifier = Modifier.width(58).height(16)) {
                Column(modifier = Modifier.width(58).height(16)) {
                    SessionCatalogRow(
                        entry = entry,
                        maximumLabelColumns = 46,
                        onClick = { selection = "open" },
                        onOpenContextMenu = { anchor, clickPosition ->
                            menuAnchor = anchor
                            menuClickPosition = clickPosition
                        },
                    )
                    Text("selection=$selection")
                }
                menuAnchor?.let { anchor ->
                    SessionCatalogContextMenuPopup(
                        entry = entry,
                        anchor = anchor,
                        createdAt = "2026-09-08 09:02:03 UTC+08:00",
                        updatedAt = "2026-09-08 10:02:03 UTC+08:00",
                        clickPosition = menuClickPosition,
                        onDismissRequest = { menuAnchor = null },
                        deleteEnabled = true,
                        onCopyId = null,
                        copyIdLabel = "Copy session ID",
                        onSetArchived = { _, archived ->
                            menuAnchor = null
                            selection = if (archived) "archive" else "unarchive"
                        },
                        onSetCompletion = { _, outcome ->
                            menuAnchor = null
                            selection = when (outcome) {
                                AgentCompletionOutcome.Success -> "complete-success"
                                AgentCompletionOutcome.Failure -> "complete-failure"
                                null -> "reopen"
                            }
                        },
                        onDelete = {
                            menuAnchor = null
                            selection = "delete"
                        },
                    )
                }
            }
        }
        }

        openMenu()
        menuSnapshot = awaitSnapshotContaining(if (entry.completionStatus != null) "[Reopen" else "[Complete as successful")
        assertTrue(entry.title in menuSnapshot, menuSnapshot)
        assertTrue("Index: ${entry.displayId}" in menuSnapshot, menuSnapshot)
        assertTrue("Created at:" in menuSnapshot, menuSnapshot)
        assertTrue("Updated at:" in menuSnapshot, menuSnapshot)
        if (jumpToEnd) {
            sendKeyEvent(KeyboardEvent(KeyboardEvent.End))
            awaitSnapshot()
        } else {
            repeat(moveDown) {
                sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
                awaitSnapshot()
            }
        }
        sendKeyEvent(KeyboardEvent(codepoint = 13))
        selectionSnapshot = awaitSnapshotContaining("selection=$expectedSelection")
    }

    return SessionCatalogMenuSelection(
        menuSnapshot = menuSnapshot,
        selectionSnapshot = selectionSnapshot,
    )
}

private data class SessionCatalogMenuSelection(
    val menuSnapshot: String,
    val selectionSnapshot: String,
)

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}
