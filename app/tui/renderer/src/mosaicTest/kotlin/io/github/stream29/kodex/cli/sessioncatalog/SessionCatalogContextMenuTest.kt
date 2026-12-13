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
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupHost
import kotlinx.coroutines.TimeoutCancellationException
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sessionCatalogContextMenuTest by testSuite {
    test("secondaryClickOpensMenuAndRoutesSuccessfulCompletion") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(4), name = "Active"),
            moveDown = false,
        ) {
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(4, 0, MouseEvent.Type.Release))
        }

        assertTrue("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("[Reopen" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=archive" in result.selectionSnapshot, result.selectionSnapshot)
    }

    test("shiftF10OpensMenuAndRoutesReopen") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(
                rootAgentId = AgentId(5),
                name = "Archived",
                archived = true,
            ),
            moveDown = false,
        ) {
            sendKeyEvent(
                KeyboardEvent(
                    codepoint = KeyboardEvent.F10,
                    modifiers = KeyboardEvent.ModifierShift,
                ),
            )
        }

        assertTrue("[Reopen" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertFalse("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=unarchive" in result.selectionSnapshot, result.selectionSnapshot)
    }

    test("menuKeyRoutesDeleteThroughContextMenu") {
        val result = selectSessionCatalogMenu(
            entry = catalogRow(rootAgentId = AgentId(6), name = "Delete target"),
            moveDown = true,
        ) {
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }

        assertTrue("[Complete as successful" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("Delete" in result.menuSnapshot, result.menuSnapshot)
        assertTrue("selection=delete" in result.selectionSnapshot, result.selectionSnapshot)
    }
}

private suspend fun selectSessionCatalogMenu(
    entry: SessionCatalogRow,
    moveDown: Boolean,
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
            TuiPopupHost(modifier = Modifier.width(58).height(14)) {
                Column(modifier = Modifier.width(58).height(14)) {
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
                        onSetCompletion = { _, outcome ->
                            menuAnchor = null
                            selection = if (outcome == null) "unarchive" else "archive"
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
        menuSnapshot = awaitSnapshotContaining(if (entry.archived) "[Reopen" else "[Complete as successful")
        assertTrue("[${entry.title}" in menuSnapshot, menuSnapshot)
        assertTrue("Index: ${entry.displayId}" in menuSnapshot, menuSnapshot)
        assertTrue("Created at:" in menuSnapshot, menuSnapshot)
        assertTrue("Updated at:" in menuSnapshot, menuSnapshot)
        if (moveDown) {
            sendKeyEvent(KeyboardEvent(KeyboardEvent.End))
            awaitSnapshot()
        }
        sendKeyEvent(KeyboardEvent(codepoint = 13))
        val expectedSelection = when {
            moveDown -> "delete"
            entry.archived -> "unarchive"
            else -> "archive"
        }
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
