package io.github.stream29.kodex.cli.sessiontabbar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarCallbacks
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarContent
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabIdentity
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuRequest
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabPresentation
import io.github.stream29.kodex.cli.components.TuiButton
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val fixedRunningIndicatorFrame = mutableStateOf("⠋")

val sessionTabBarRendererTest by testSuite {
    test("selected tab uses reverse video and null selection leaves tabs uninverted") {
        val identity = SessionTabIdentity("persisted")
        var selected by mutableStateOf<SessionTabIdentity?>(null)
        val snapshots = SnapshotStrategy { mosaic ->
            mosaic.draw().render(AnsiLevel.ANSI16, supportsKittyUnderlines = false)
        }
        val callbacks = RecordingCallbacks()
        fun inverted(label: String) = Regex("\u001B\\[(?:[0-9]+;)*7m\\[${Regex.escape(label)}]")
        runMosaicTest(snapshotStrategy = snapshots) {
            val newSession = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        SessionTabBarContent(
                            SessionTabBarState(listOf(SessionTabPresentation(identity, "Persisted")), selected),
                            callbacks,
                            rememberMosaicSessionTabBarRenderer(40, fixedRunningIndicatorFrame),
                        )
                    }
                }
            }
            assertTrue("[+]" in newSession, newSession)
            assertFalse(inverted("Persisted").containsMatchIn(newSession), newSession)
            selected = identity
            val persisted = awaitSnapshot()
            assertTrue(inverted("Persisted").containsMatchIn(persisted), persisted)
        }
    }

    test("empty tabs retain leading action pointer and keyboard callbacks") {
        var revision by mutableStateOf(0)
        val recording = RecordingCallbacks(onLeading = { revision++ })
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(Modifier.width(32)) {
                        SessionTabBarContent(
                            SessionTabBarState(emptyList(), null),
                            recording,
                            rememberMosaicSessionTabBarRenderer(32, fixedRunningIndicatorFrame),
                        )
                        Text("revision=$revision")
                    }
                }
            }
            assertTrue("[+]" in initial, initial)
            assertFalse("[Sessions]" in initial, initial)
            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            assertEquals(1, recording.leadingCount)
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshot()
            assertEquals(2, recording.leadingCount)
        }
        assertTrue(recording.selected.isEmpty())
    }

    for (width in listOf(1, 3, 4, 5, 16, 32)) {
        test("empty top bar clips to $width columns and pages back to leading action") {
            val callbacks = RecordingCallbacks()
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Box(Modifier.width(width)) {
                            SessionTabBarContent(
                                SessionTabBarState(emptyList(), null),
                                callbacks,
                                rememberMosaicSessionTabBarRenderer(width, fixedRunningIndicatorFrame),
                            )
                        }
                    }
                }
                assertTrue(initial.lines().all { it.length <= width }, initial)
                // Empty tabs leave paging available to the outer controls viewport when narrower than [+] + 1 tab col.
                val pages = if (width < 5) (5 - width + width - 1) / width else 0
                var end = initial
                repeat(pages) {
                    sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
                    end = awaitSnapshot()
                }
                assertTrue(end.lines().all { it.length <= width }, end)
                var start = end
                repeat(pages) {
                    sendKeyEvent(KeyboardEvent(KeyboardEvent.PageUp))
                    start = awaitSnapshot()
                }
                assertTrue(start.startsWith("[+]".take(width)), start)
            }
        }
    }

    test("compact leading action leaves room for three tabs and their close controls") {
        val tabs = (0..3).map { index ->
            SessionTabPresentation(SessionTabIdentity("tab-$index"), "Tab $index")
        }
        val state = SessionTabBarState(tabs, tabs.first().identity)
        val callbacks = RecordingCallbacks()
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(36)) {
                        SessionTabBarContent(
                            state = state,
                            callbacks = callbacks,
                            renderer = rememberMosaicSessionTabBarRenderer(36, fixedRunningIndicatorFrame),
                        )
                    }
                }
            }
            assertTrue("[+] [Tab 0][×] [Tab 1][×] [Tab 2][×]" in snapshot, snapshot)
        }
    }

    test("ordering, running label truncation, selected bounds, and compact controls are preserved") {
        val state = SessionTabBarState(
            tabs = listOf(
                SessionTabPresentation(SessionTabIdentity("first"), "First"),
                SessionTabPresentation(
                    SessionTabIdentity("running"),
                    "abcdefghijklmnopqrstuv",
                    running = true,
                ),
            ),
            selected = SessionTabIdentity("running"),
        )
        val callbacks = RecordingCallbacks()

        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        SessionTabBarContent(
                            state = state,
                            callbacks = callbacks,
                            renderer = rememberMosaicSessionTabBarRenderer(40, fixedRunningIndicatorFrame),
                        )
                    }
                }
            }
            assertTrue("[+]" in snapshot, snapshot)
            assertFalse("[Sessions]" in snapshot, snapshot)
            assertTrue("[First]" in snapshot, snapshot)
            assertTrue("[⠋" in snapshot, snapshot)
            assertFalse("abcdefghijklmnopqrstuv" in snapshot, snapshot)
            assertTrue(snapshot.indexOf("[First]") < snapshot.indexOf("[⠋"), snapshot)
            assertFalse("  " in snapshot, snapshot)
        }

        assertEquals(
            SessionTabBounds(start = 0, endExclusive = 8),
            sessionTabBounds(listOf("one"), 0),
        )
        assertEquals(
            SessionTabBounds(start = 9, endExclusive = 17),
            sessionTabBounds(listOf("one", "two"), 1),
        )
        assertNull(sessionTabBounds(listOf("only"), 1))
        assertNotNull(sessionTabBounds(listOf("first", "second"), 1))
    }

    test("primary and secondary pointer actions retain exact tab identity") {
        val first = SessionTabIdentity("first")
        val second = SessionTabIdentity("second")
        val state = SessionTabBarState(
            tabs = listOf(
                SessionTabPresentation(first, "First"),
                SessionTabPresentation(second, "Second"),
            ),
            selected = first,
        )
        val callbacks = RecordingCallbacks()
        var menu: SessionTabMenuRequest? = null

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(80)) {
                        SessionTabBarContent(
                            state = state,
                            callbacks = callbacks,
                            renderer = rememberMosaicSessionTabBarRenderer(80, fixedRunningIndicatorFrame),
                            onOpenTabMenu = { request -> menu = request },
                        )
                    }
                }
            }

            val firstColumn = initial.indexOf("[First]") + 1
            val secondColumn = initial.indexOf("[Second]") + 1
            sendMouseEvent(MouseEvent(firstColumn, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(firstColumn, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            assertEquals(listOf(first), callbacks.selected)
            assertNull(menu)

            sendMouseEvent(MouseEvent(secondColumn, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(secondColumn, 0, MouseEvent.Type.Release))
            awaitSnapshot()
        }

        assertEquals(second, menu?.identity)
        assertEquals("Second", menu?.label)
        assertTrue((menu?.placement as? MosaicSessionTabMenuPlacement)?.anchor?.isPlaced == true)
    }

    test("a removed identity is rejected before a delayed pointer callback") {
        val first = SessionTabIdentity("first")
        val second = SessionTabIdentity("second")
        var state by mutableStateOf(
            SessionTabBarState(
                listOf(
                    SessionTabPresentation(first, "First"),
                    SessionTabPresentation(second, "Second"),
                ),
                first,
            ),
        )
        val callbacks = RecordingCallbacks()
        var menus = 0

        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(80)) {
                        SessionTabBarContent(
                            state = state,
                            callbacks = callbacks,
                            renderer = rememberMosaicSessionTabBarRenderer(80, fixedRunningIndicatorFrame),
                            onOpenTabMenu = { menus++ },
                        )
                    }
                }
            }
            val secondColumn = initial.indexOf("[Second]") + 1
            state = SessionTabBarState(
                listOf(SessionTabPresentation(first, "First")),
                first,
            )
            val replacement = awaitSnapshot()
            assertTrue("[First]" in replacement, replacement)
            assertFalse("[Second]" in replacement, replacement)
            sendMouseEvent(MouseEvent(secondColumn, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
            sendMouseEvent(MouseEvent(secondColumn, 0, MouseEvent.Type.Release))
        }

        assertTrue(callbacks.selected.isEmpty())
        assertEquals(0, menus)
    }
}

private class RecordingCallbacks(
    private val onLeading: () -> Unit = {},
) : SessionTabBarCallbacks {
    val selected = mutableListOf<SessionTabIdentity>()
    var leadingCount = 0

    override fun select(identity: SessionTabIdentity) {
        selected += identity
    }

    override val leadingAction: @Composable () -> Unit = {
        TuiButton("+", onClick = {
            leadingCount++
            onLeading()
        })
    }
}
