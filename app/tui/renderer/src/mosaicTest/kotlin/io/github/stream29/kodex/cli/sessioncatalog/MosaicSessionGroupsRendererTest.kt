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
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val mosaicSessionGroupsRendererTest by testSuite {
    test("group path hover wraps in the host beside the whole row and leaves its actions usable") {
        val path = "/group-hover/" + "abcdefghijklmnopqrstuvwxyz".repeat(2)
        val available = 80 - PanelWidth - 1
        val firstLine = path.take(available)
        val lastLine = path.drop(available)
        var created by mutableStateOf<SessionGroupKey?>(null)
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(80).height(8)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        renderer.Panel(
                            listOf(groupHeader().copy(cwd = path), sessionRow(3, "Adjacent session")),
                            false, {}, {}, {}, { created = it }, {}, {}, {}, { _, _ -> }, {}, {}, {},
                        )
                        Text(List(8) { row ->
                            if (row == 7 && created != null) "Created session" else "#".repeat(available + 1)
                        }.joinToString("\n"))
                    }
                    renderer.Overlays()
                }
            }
            fun move(x: Int, y: Int) = sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Motion))
            move(3, 1)
            val popup = awaitText(firstLine)
            assertEquals("[+][…]#$firstLine", popup.lines()[1].drop(PanelWidth - 6))
            assertEquals(lastLine.padEnd(available), popup.lines()[2].padEnd(80).drop(PanelWidth + 1))
            assertTrue(popup.lines()[2].startsWith("  [Adjacent session]"), popup)

            move(19, 1)
            awaitText("[+][…]", absent = "/group-hover/")
            click(19, 1)
            awaitText("Created session")
            assertEquals(path, created?.cwd)

            move(3, 1)
            awaitText(firstLine)
            click(22, 1)
            awaitText("Show archived", absent = "/group-hover/")
        }
    }

    test("group path hover flips in a narrow host and disappears when neither side has room") {
        val path = "/flip-path/" + "more/segments/".repeat(10)
        var hostWidth by mutableStateOf(42)
        var inset by mutableStateOf(12)
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(hostWidth).height(5)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        Spacer(Modifier.width(inset))
                        renderer.Panel(
                            listOf(groupHeader().copy(cwd = path)),
                            false, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {},
                        )
                    }
                    renderer.Overlays()
                }
            }
            sendMouseEvent(MouseEvent(14, 1, MouseEvent.Type.Motion))
            val popup = awaitText("/flip-path/")
            assertTrue(popup.lines()[1].startsWith("/flip-path/ "), popup)
            assertTrue(popup.lines()[1].endsWith("[+][…]"), popup)
            assertTrue(popup.lines()[0].startsWith("            Sessions"), popup)

            hostWidth = PanelWidth + 1
            inset = 0
            val noRoom = awaitText("[+][…]", absent = "/flip-path/")
            assertTrue(noRoom.lines()[1].startsWith(" ▾ No directory"), noRoom)
        }
    }

    test("nullable directory actions stay anchored and pass null to the caller") {
        var archived by mutableStateOf(false)
        var archivedDirectories by mutableStateOf(false)
        var panelMounted by mutableStateOf(true)
        val created = mutableListOf<String?>()
        val toggled = mutableListOf<String?>()
        val panelActions = mutableListOf<String>()
        runMosaicTest {
            val first = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(8)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        if (panelMounted) {
                            renderer.Panel(
                                rows = listOf(groupHeader(showArchived = archived)),
                                showArchivedDirectories = archivedDirectories,
                                onToggleArchivedDirectories = { archivedDirectories = !archivedDirectories },
                                onNewSession = { panelActions += "new" },
                                onToggleGroup = {},
                                onNewInGroup = { created += it.cwd },
                                onToggleArchived = { toggled += it.cwd; archived = !archived },
                                onToggleLimit = {},
                                onOpen = {},
                                onContextMenu = { _, _ -> },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleEnvironmentArchived = {},
                            )
                        } else {
                            Text("Panel closed")
                        }
                    }
                    renderer.Overlays()
                }
            }
            assertTrue(first.lineSequence().first().contains("[+][…]"), first)
            assertFalse(first.lineSequence().first().contains("↻"), first)
            assertFalse(first.lineSequence().first().contains("—"), first)
            assertTrue(first.lineSequence().drop(1).first().contains("[+][…]"), first)

            click(22, 0)
            awaitText("[ ] Show archived directories")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("[+][…]", absent = "Show archived directories")
            assertTrue(archivedDirectories)
            assertFalse(archived)
            click(22, 0)
            awaitText("[x] Show archived directories")
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitText("[+][…]", absent = "Show archived directories")
            assertTrue(archivedDirectories)

            click(19, 0)
            click(19, 1)
            click(22, 1)
            val menu = awaitText("[ ] Show archived")
            // The narrow panel ends at 24, so this popup is drawn in the wider root host.
            assertTrue(menu.lineSequence().any { it.indexOf("Show archived") >= PanelWidth }, menu)
            assertEquals(listOf("new"), panelActions)
            assertEquals(listOf<String?>(null), created)

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("[+][…]", absent = "Show archived")
            assertEquals(listOf<String?>(null), toggled)
            click(22, 1)
            awaitText("[x] Show archived")
            panelMounted = false
            awaitText("Panel closed", absent = "Show archived")
        }
    }

    test("session rows indent twice; pointer and keyboard menus retain the exact target") {
        var context by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
        val opened = mutableListOf<AgentId>()
        val renamed = mutableListOf<AgentId>()
        val firstRow = sessionRow(4, "First", selected = true)
        val secondRow = sessionRow(5, "Second", archived = true)
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(10)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        renderer.Panel(
                            rows = listOf(groupHeader(), firstRow, secondRow, SessionGroupRow.Limit(null, 7)),
                            showArchivedDirectories = false,
                            onToggleArchivedDirectories = {},
                            onNewSession = {},
                            onToggleGroup = {},
                            onNewInGroup = {},
                            onToggleArchived = {},
                            onToggleLimit = {},
                            onOpen = { opened += it.entry.rootAgentId },
                            onContextMenu = { row, origin -> context = row to origin },
                            onToggleEnvironment = {},
                            onNewInEnvironment = {},
                            onToggleEnvironmentArchived = {},
                        )
                        context?.let { (row, origin) ->
                            renderer.ContextMenu(
                                row, origin,
                                onDismiss = { context = null },
                                onRename = { renamed += row.entry.rootAgentId; context = null },
                                onToggleArchived = { context = null },
                                onDelete = { context = null },
                            )
                        }
                    }
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertTrue(lines[2].startsWith("  [First]"), screen)
            assertTrue(lines[3].startsWith("  [Second]"), screen)
            assertTrue(lines[4].startsWith("  Show more (7)"), screen)

            click(9, 3, MouseEvent.Button.Right)
            val menu = awaitText("Unarchive")
            assertTrue("Index: 5" in menu && "Rename" in menu && "Delete" in menu, menu)
            assertEquals(secondRow, context?.first)
            assertEquals(IntOffset(7, 0), (context?.second as MosaicCatalogOrigin).clickPosition)
            assertTrue(opened.isEmpty())

            // Rename is first actionable item; its callback closes this exact opening.
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("Show more (7)", absent = "Unarchive")
            assertEquals(listOf(AgentId(5)), renamed)

            click(5, 2)
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.F10, modifiers = KeyboardEvent.ModifierShift))
            val keyboardMenu = awaitText("Index: 4")
            assertFalse("Unarchive" in keyboardMenu, keyboardMenu)
            assertEquals(listOf(AgentId(4)), opened)
            assertEquals(firstRow, context?.first)
            assertNull((context?.second as MosaicCatalogOrigin).clickPosition)
        }
    }

    test("one large group only reads rows near the visible viewport") {
        var accessCount = 0
        val rows = object : AbstractList<SessionGroupRow>() {
            override val size: Int = 2_001
            override fun get(index: Int): SessionGroupRow {
                accessCount++
                return if (index == 0) groupHeader() else sessionRow(index, "Session entry $index")
            }
        }
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(40).height(4)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    renderer.Panel(
                        rows = rows,
                        showArchivedDirectories = false,
                        onToggleArchivedDirectories = {},
                        onNewSession = {},
                        onToggleGroup = {},
                        onNewInGroup = {},
                        onToggleArchived = {},
                        onToggleLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = {},
                        onNewInEnvironment = {},
                        onToggleEnvironmentArchived = {},
                    )
                    renderer.Overlays()
                }
            }
            assertTrue("Session entry 1]" in screen, screen)
            assertTrue(accessCount in 1..500, "Viewport read $accessCount rows from ${rows.size}")
        }
    }

    test("three-level env-path-session rows render distinct environments, directories, and + targets") {
        val sharedCwd = "/workspace/app"
        val createdInGroups = mutableListOf<SessionGroupKey>()
        val createdInEnvs = mutableListOf<String>()
        val toggledEnvs = mutableListOf<String>()
        val archiveToggles = mutableListOf<String>()
        val toggledGroups = mutableListOf<SessionGroupKey>()
        val rows = listOf(
            SessionGroupRow.EnvironmentHeader(
                environmentId = "local",
                title = "local",
                status = EnvironmentStatus.Online,
                expanded = true,
                hasRunning = false,
                directoryCount = 1,
            ),
            SessionGroupRow.Header(
                cwd = sharedCwd,
                title = "app",
                subtitle = null,
                expanded = true,
                showArchived = false,
                hasRunning = false,
                environmentId = "local",
                environmentLabel = "local",
                environmentStatus = EnvironmentStatus.Online,
            ),
            SessionGroupRow.Entry(
                cwd = sharedCwd,
                entry = SessionCatalogEntry(AgentId(10), name = "Local session", environmentId = "local"),
                selected = false,
                environmentId = "local",
            ),
            SessionGroupRow.EnvironmentHeader(
                environmentId = "macbook",
                title = "macbook",
                status = EnvironmentStatus.Offline,
                expanded = true,
                hasRunning = false,
                directoryCount = 1,
            ),
            SessionGroupRow.Header(
                cwd = sharedCwd,
                title = "app",
                subtitle = null,
                expanded = true,
                showArchived = false,
                hasRunning = false,
                environmentId = "macbook",
                environmentLabel = "macbook",
                environmentStatus = EnvironmentStatus.Offline,
            ),
            SessionGroupRow.Entry(
                cwd = sharedCwd,
                entry = SessionCatalogEntry(AgentId(20), name = "Mac session", environmentId = "macbook"),
                selected = true,
                environmentId = "macbook",
            ),
        )
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(10)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = 34)
                    renderer.Panel(
                        rows = rows,
                        showArchivedDirectories = false,
                        onToggleArchivedDirectories = {},
                        onNewSession = {},
                        onToggleGroup = { toggledGroups += it },
                        onNewInGroup = { createdInGroups += it },
                        onToggleArchived = {},
                        onToggleLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = { toggledEnvs += it },
                        onNewInEnvironment = { createdInEnvs += it },
                        onToggleEnvironmentArchived = { archiveToggles += it },
                    )
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertTrue("▾ ● local" in lines[1], screen)
            assertTrue(lines[2].startsWith(" ▾ app"), screen)
            assertTrue("  [Local session]" in lines[3], screen)
            assertTrue(lines[1].startsWith("▾ ● local"), screen)
            assertTrue(lines[4].startsWith("▾ ● macbook (offline)"), screen)
            assertTrue(lines[5].startsWith(" ▾ app"), screen)
            assertTrue("  [Mac session]" in lines[6], screen)
            assertTrue(lines.all { it.length <= 34 }, screen)

            click(lines[1].indexOf("[+]") + 1, 1)
            click(lines[2].indexOf("[+]") + 1, 2)
            click(lines[5].indexOf("[+]") + 1, 5)
            click(2, 4)
            click(2, 5)
            awaitText("▾ ● macbook (offline)")
            click(lines[4].indexOf("[…]") + 1, 4)
            awaitText("[ ] Show archived")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("▾ ● macbook (offline)", absent = "Show archived")
        }
        assertEquals(listOf("local"), createdInEnvs)
        assertEquals(listOf("macbook"), toggledEnvs)
        assertEquals(listOf("macbook"), archiveToggles)
        assertEquals(
            listOf(
                SessionGroupKey(environmentId = "local", cwd = sharedCwd),
                SessionGroupKey(environmentId = "macbook", cwd = sharedCwd),
            ),
            createdInGroups,
        )
        assertEquals(listOf(SessionGroupKey(environmentId = "macbook", cwd = sharedCwd)), toggledGroups)
    }
}

private const val PanelWidth = 24

private fun groupHeader(showArchived: Boolean = false) = SessionGroupRow.Header(
    cwd = null,
    title = "No directory",
    subtitle = null,
    expanded = true,
    showArchived = showArchived,
    hasRunning = false,
)

private fun sessionRow(index: Int, name: String, selected: Boolean = false, archived: Boolean = false) =
    SessionGroupRow.Entry(null, SessionCatalogEntry(AgentId(index), name = name, archived = archived), selected)

private fun TestMosaic<String>.click(x: Int, y: Int, button: MouseEvent.Button = MouseEvent.Button.Left) {
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Press, button))
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Release))
}

private suspend fun TestMosaic<String>.awaitText(present: String, absent: String? = null): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (present in latest && (absent == null || absent !in latest)) return latest
    }
    error("Expected '$present' without '$absent' in:\n$latest")
}
