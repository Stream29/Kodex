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
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarCallbacks
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarContent
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabIdentity
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabPresentation
import io.github.stream29.kodex.cli.sessiontabbar.rememberMosaicSessionTabBarRenderer
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

val sessionTabContextMenuTest by testSuite {
    test("persistedTabOffersAndRoutesArchiveAndCloseWithoutCompletion") {
        val fixture = SessionViewModelTestFixture.create(this)
        try {
            val target = fixture.persistedSession("Persisted")
            var selection by mutableStateOf("none")
            var menuSnapshot = ""

            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        val anchor = rememberTuiPopupAnchor()
                        TuiPopupHost(modifier = Modifier.width(48).height(20)) {
                            Column(modifier = Modifier.width(48).height(20)) {
                                Text("session tab", modifier = Modifier.tuiPopupAnchor(anchor))
                                Text("selection=$selection")
                            }
                            SessionTabContextMenuPopup(
                                target = target,
                                statusLabels = listOf("Active"),
                                createdAt = "2026-09-08 09:02:03 UTC+08:00",
                                updatedAt = "2026-09-08 10:02:03 UTC+08:00",
                                anchor = anchor,
                                clickPosition = null,
                                onDismiss = {},
                                onClose = { selection = "close" },
                                onSetArchived = { archived -> selection = if (archived) "archive" else "unarchive" },
                                onArchiveAndClose = { selected ->
                                    assertSame(target, selected)
                                    selection = "archive-and-close"
                                },
                                onRename = { selection = "rename" },
                                onDelete = { selection = "delete" },
                            )
                        }
                    }
                }

                menuSnapshot = awaitSnapshotContaining("Archive and close")
                repeat(3) {
                    sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
                    awaitSnapshot()
                }
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitSnapshot()
            }

            assertEquals("archive-and-close", selection)
            assertTrue("Session #${target.agentId.value}" in menuSnapshot, menuSnapshot)
            assertTrue("Status: Active" in menuSnapshot, menuSnapshot)
            assertFalse('\u00B7' in menuSnapshot, menuSnapshot)
            assertTrue("Created at: 2026-09-08 09:02:03 UTC+08:00" in menuSnapshot, menuSnapshot)
            assertTrue("Updated at: 2026-09-08 10:02:03 UTC+08:00" in menuSnapshot, menuSnapshot)
            assertTrue("Rename" in menuSnapshot, menuSnapshot)
            assertTrue("Close tab" in menuSnapshot, menuSnapshot)
            assertTrue("Archive" in menuSnapshot, menuSnapshot)
            assertTrue("Archive and close" in menuSnapshot, menuSnapshot)
            assertTrue("Delete" in menuSnapshot, menuSnapshot)
            assertFalse("Complete as successful" in menuSnapshot, menuSnapshot)
            assertFalse("Complete as failed" in menuSnapshot, menuSnapshot)
            assertFalse("Reopen" in menuSnapshot, menuSnapshot)
            assertFalse("Stop" in menuSnapshot, menuSnapshot)
        } finally {
            fixture.close()
        }
    }

    test("disabled Delete is red, scheduled root omits Archive and completion, and keyboard selection skips disabled items") {
        var action = ""
        runMosaicTest {
            setContentAndSnapshot {
                TuiTheme(colorScheme = TuiTheme.colorScheme.copy(error = Color(171, 31, 47))) {
                    TuiPopupHost(Modifier.width(52).height(18)) {
                        val anchor = rememberTuiPopupAnchor()
                        Text("Tab origin", Modifier.tuiPopupAnchor(anchor))
                        MosaicApplicationMenuRenderer(this).Tab(
                            io.github.stream29.kodex.cli.sessiontabbar.MosaicSessionTabMenuPlacement(anchor, null),
                            applicationTabMenuEntries(
                                AgentId(17), "Running root", role = AgentTabRole.Root, openReady = true,
                                completionStatus = null, createdAt = null, updatedAt = null, deleteEnabled = false,
                                onCopyText = null, onRename = { action = "rename" }, onClose = { action = "close" },
                                onReopen = {}, onDelete = { action = "delete" },
                                sessionLifecycle = SessionLifecycle.Scheduled,
                                onSetArchived = { action = "archive" },
                                onArchiveAndClose = { action = "archive-and-close" },
                                onComplete = { action = it.name },
                                statusLabels = listOf("Scheduled", "Running"),
                            ),
                            onDismiss = {},
                        )
                    }
                }
            }
            val menu = awaitSnapshotContaining("Delete")
            assertTrue("Session #17" in menu, menu)
            assertTrue("Status: Scheduled, Running" in menu, menu)
            assertFalse('\u00B7' in menu, menu)
            assertFalse("Archive" in menu, menu)
            assertFalse("Archive and close" in menu, menu)
            assertFalse("Complete as successful" in menu || "Complete as failed" in menu || "Reopen" in menu || "Stop" in menu, menu)
            val colored = draw().render(AnsiLevel.TRUECOLOR, false)
            assertTrue(colored.lines().any { "38;2;171;31;47" in it && "Delete" in it }, colored)
            sendKeyEvent(KeyboardEvent(KeyboardEvent.End))
            withTimeoutOrNull(100) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(13))
            withTimeoutOrNull(100) { awaitSnapshot() }
            assertEquals("close", action)
        }
    }

    test("child tab completes without closing even while running and omits archive rename and delete") {
        var action = ""
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(52).height(18)) {
                    val anchor = rememberTuiPopupAnchor()
                    Text("Child tab", Modifier.tuiPopupAnchor(anchor))
                    MosaicApplicationMenuRenderer(this).Tab(
                        io.github.stream29.kodex.cli.sessiontabbar.MosaicSessionTabMenuPlacement(anchor, null),
                        applicationTabMenuEntries(
                            AgentId(21), "Child worker", role = AgentTabRole.Subagent(AgentId(17), AgentId(17)), openReady = true,
                            completionStatus = null, createdAt = null, updatedAt = null, deleteEnabled = false,
                            onCopyText = null, onRename = { action = "rename" }, onClose = { action = "close" },
                            onReopen = { action = "reopen" }, onDelete = { action = "delete" },
                            onComplete = { action = "complete-${it.name}" },
                            statusLabels = listOf("Open", "Running"),
                        ),
                        onDismiss = {},
                    )
                }
            }
            val menu = awaitSnapshotContaining("Complete as successful")
            assertTrue("Agent #21" in menu, menu)
            assertTrue("Status: Open, Running" in menu, menu)
            assertFalse('\u00B7' in menu, menu)
            assertTrue("Close tab" in menu && "Complete as failed" in menu, menu)
            assertFalse("Rename" in menu || "Delete" in menu || "Archive" in menu || "Unarchive" in menu || "Stop" in menu, menu)
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            withTimeoutOrNull(100) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(13))
            withTimeoutOrNull(100) { awaitSnapshot() }
            assertEquals("complete-Success", action)
        }
    }

    test("right click on the close control opens the exact tab menu and close gestures use the shared callback") {
        val first = SessionTabIdentity("first")
        val last = SessionTabIdentity("last")
        val closed = mutableListOf<SessionTabIdentity>()
        val menus = mutableListOf<SessionTabIdentity>()
        runMosaicTest {
            val screen = setContentAndSnapshot {
                SessionTabBarContent(
                    state = SessionTabBarState(listOf(
                        SessionTabPresentation(first, "First"),
                        SessionTabPresentation(last, "Last"),
                    ), first),
                    callbacks = object : SessionTabBarCallbacks {
                        override fun select(identity: SessionTabIdentity) = error("Unexpected selection: $identity")
                        override fun close(identity: SessionTabIdentity) { closed += identity }
                    },
                    renderer = rememberMosaicSessionTabBarRenderer(48, mutableStateOf("")),
                    onOpenTabMenu = { menus += it.identity },
                )
            }
            fun click(column: Int, button: MouseEvent.Button) {
                sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Press, button))
                sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Release))
            }
            click(screen.indexOf('×'), MouseEvent.Button.Right)
            click(screen.lastIndexOf('×'), MouseEvent.Button.Left)
            click(screen.indexOf("First") + 1, MouseEvent.Button.Middle)
            withTimeoutOrNull(100) { awaitSnapshot() }
            assertEquals(listOf(first), menus)
            assertEquals(listOf(last, first), closed)
        }
    }

    test("emptyTabBarRendersNoPlusAndNoTabContextMenu") {
        var menus = 0
        val callbacks = object : SessionTabBarCallbacks {
            override fun select(identity: SessionTabIdentity) = Unit
        }
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(48)) {
                    SessionTabBarContent(
                        state = SessionTabBarState(emptyList(), null),
                        callbacks = callbacks,
                        renderer = rememberMosaicSessionTabBarRenderer(48, mutableStateOf("")),
                        onOpenTabMenu = { menus++ },
                    )
                }
            }
            }
            assertFalse("[+]" in snapshot, snapshot)
            sendMouseEvent(MouseEvent(46, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(46, 0, MouseEvent.Type.Release))
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.F10, modifiers = KeyboardEvent.ModifierShift))
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Menu))
        }
        assertEquals(0, menus)
    }
}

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
