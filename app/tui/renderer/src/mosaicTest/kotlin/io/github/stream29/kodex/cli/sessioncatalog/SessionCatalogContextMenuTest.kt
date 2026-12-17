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
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupHost
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionCatalogContextMenuTest by testSuite {
    test("secondaryClickOpensActiveRootMenuWithArchiveAndDeleteOnly") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(4), name = "Active"),
            moveDown = 0,
            expectedSelection = "archive",
        ) {
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Release))
        }

        assertTrue("Session #4" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Status: Active" in result.menuSnapshot, result.menuSnapshot)
        assertFalse('\u00B7' in result.menuSnapshot, result.menuSnapshot)
        assertTrue("[Archive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Complete as failed" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Reopen" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Unarchive" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Stop" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=archive" in result.selectionSnapshot, result.selectionSnapshot)
    }

    test("shiftF10OpensArchivedRootMenuAndRoutesUnarchive") {
        val archivedEntry = catalogRow(
            rootAgentId = AgentId(5),
            name = "Archived",
            lifecycle = SessionLifecycle.Archived(Instant.parse("2026-09-08T10:02:03Z")),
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

        assertTrue("Session #5" in unarchived.menuSnapshot, unarchived.menuSnapshot)
        val menuBody = unarchived.menuSnapshot.substringAfter("Session #5")
        assertTrue("Status: Archived" in menuBody, unarchived.menuSnapshot)
        assertFalse('\u00B7' in unarchived.menuSnapshot, unarchived.menuSnapshot)
        assertTrue("[Unarchive" in menuBody, unarchived.menuSnapshot)
        assertTrue("Delete" in menuBody, unarchived.menuSnapshot)
        assertFalse("[Archive" in menuBody, unarchived.menuSnapshot)
        assertFalse("Complete as successful" in menuBody, unarchived.menuSnapshot)
        assertFalse("Reopen" in menuBody, unarchived.menuSnapshot)
        assertTrue("selection=unarchive" in unarchived.selectionSnapshot, unarchived.selectionSnapshot)
    }

    test("scheduledRootOmitsArchiveAndRoutesDelete") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(
                rootAgentId = AgentId(7),
                name = "Scheduled",
                lifecycle = SessionLifecycle.Scheduled,
            ),
            moveDown = 0,
            expectedSelection = "delete",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("Session #7" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Status: Scheduled" in result.menuSnapshot, result.menuSnapshot)
        assertFalse('\u00B7' in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Archive" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Unarchive" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Reopen" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=delete" in result.selectionSnapshot, result.selectionSnapshot)
    }

    test("childMenuRoutesCompletionWhileRunningAndReopenWhenCompleted") {
        val runningChild = catalogRow(
            rootAgentId = AgentId(6),
            name = "Running child",
            isChild = true,
            running = true,
        )
        val completed = selectSessionCatalogMenu(
            entry = runningChild,
            moveDown = 0,
            expectedSelection = "complete-success",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("Agent #6" in completed.menuSnapshot, completed.menuSnapshot)
        assertTrue("Status: Open, Running" in completed.menuSnapshot, completed.menuSnapshot)
        assertFalse('\u00B7' in completed.menuSnapshot, completed.menuSnapshot)
        assertTrue("[Complete as successful" in completed.menuSnapshot, completed.menuSnapshot)
        assertTrue("Complete as failed" in completed.menuSnapshot, completed.menuSnapshot)
        assertFalse("Archive" in completed.menuSnapshot || "Unarchive" in completed.menuSnapshot, completed.menuSnapshot)
        assertFalse("Delete" in completed.menuSnapshot || "Rename" in completed.menuSnapshot || "Stop" in completed.menuSnapshot, completed.menuSnapshot)
        assertTrue("selection=complete-success" in completed.selectionSnapshot, completed.selectionSnapshot)

        val failed = selectSessionCatalogMenu(
            entry = runningChild,
            moveDown = 1,
            expectedSelection = "complete-failure",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }
        assertTrue("selection=complete-failure" in failed.selectionSnapshot, failed.selectionSnapshot)

        val reopened = selectSessionCatalogMenu(
            entry = catalogRow(
                rootAgentId = AgentId(8),
                name = "Done child",
                isChild = true,
                completion = AgentStateValue.Completed.Success,
            ),
            moveDown = 0,
            expectedSelection = "reopen",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }
        assertTrue("Agent #8" in reopened.menuSnapshot, reopened.menuSnapshot)
        assertTrue("Status: Completed" in reopened.menuSnapshot, reopened.menuSnapshot)
        assertTrue("[Reopen" in reopened.menuSnapshot, reopened.menuSnapshot)
        assertFalse("Archive" in reopened.menuSnapshot || "Delete" in reopened.menuSnapshot, reopened.menuSnapshot)
        assertTrue("selection=reopen" in reopened.selectionSnapshot, reopened.selectionSnapshot)
    }

    test("menuKeyRoutesDeleteThroughRootContextMenu") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(9), name = "Delete target"),
            jumpToEnd = true,
            expectedSelection = "delete",
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("[Archive" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("Complete as successful" in result.menuSnapshot, result.menuSnapshot)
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
                            deleteEnabled = !entry.isChild,
                            onCopyId = null,
                            copyIdLabel = if (entry.isChild) "Copy agent ID" else "Copy session ID",
                            onSetArchived = if (entry.isChild) null else { _, archived ->
                                menuAnchor = null
                                selection = if (archived) "archive" else "unarchive"
                            },
                            onSetCompletion = if (entry.isChild) { _, outcome ->
                                menuAnchor = null
                                selection = when (outcome) {
                                    AgentCompletionOutcome.Success -> "complete-success"
                                    AgentCompletionOutcome.Failure -> "complete-failure"
                                    null -> "reopen"
                                }
                            } else null,
                            onDelete = if (entry.isChild) null else ({
                                menuAnchor = null
                                selection = "delete"
                            }),
                        )
                    }
                }
            }
        }

        openMenu()
        val expectedHeader = if (entry.isChild) "Agent #${entry.displayId}" else "Session #${entry.displayId}"
        menuSnapshot = awaitSnapshotContaining(expectedHeader)
        assertTrue(entry.title in menuSnapshot, menuSnapshot)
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
