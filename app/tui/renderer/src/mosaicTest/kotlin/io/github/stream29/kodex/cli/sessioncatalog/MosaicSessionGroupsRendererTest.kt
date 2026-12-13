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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val mosaicSessionGroupsRendererTest by testSuite {
    test("catalog disclosures underline on colored surfaces and the limit action inverts") {
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(8)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = 34)
                    renderer.Panel(
                        listOf(
                            SessionGroupRow.EnvironmentHeader("env", "Environment", EnvironmentStatus.Offline, true, false, 1),
                            SessionGroupRow.TaskEnvironmentHeader(
                                TaskSessionStatus.Idle, "env", "Task environment", EnvironmentStatus.Offline, true, false, 1,
                            ),
                            groupHeader().copy(
                                subtitle = "2 sessions", environmentId = "env", environmentStatus = EnvironmentStatus.Offline,
                            ),
                            SessionGroupRow.Limit(null, 7),
                        ),
                        "Sessions", false, "Show archived", false, {}, null, null, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {}, null,
                    )
                }
            }
            // Options is initially focused by Mosaic.
            kotlinx.coroutines.withTimeoutOrNull(100) { awaitSnapshot() }
            for (label in listOf("Environment", "Task environment", "No directory", "Show more")) {
                sendKeyEvent(KeyboardEvent(9))
                val wantsInvert = label == "Show more"
                var line = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { label in it }
                repeat(8) {
                    val matched = if (wantsInvert) ("\u001B[7m" in line || ";7m" in line)
                    else ("\u001B[4m" in line || ";4m" in line)
                    if (matched) return@repeat
                    kotlinx.coroutines.withTimeoutOrNull(100) { awaitSnapshot() }
                    line = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { label in it }
                }
                if (wantsInvert) {
                    assertTrue("\u001B[7m" in line || ";7m" in line, line)
                } else {
                    assertTrue("\u001B[4m" in line || ";4m" in line, line)
                    assertFalse("\u001B[7m" in line || ";7m" in line, line)
                }
            }
        }
    }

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
                            "Sessions", false, "Show archived", false, {}, {}, {}, {}, { created = it }, {}, {}, { _, _ -> }, {}, {},
                            {}, {}, {}, null,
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
            assertEquals("[+]#$firstLine", popup.lines()[1].drop(PanelWidth - 3))
            assertEquals(lastLine.padEnd(available), popup.lines()[2].padEnd(80).drop(PanelWidth + 1))
            assertTrue(popup.lines()[2].startsWith("  [Adjacent session]"), popup)

            move(22, 1)
            awaitText("[+]", absent = "/group-hover/")
            click(22, 1)
            awaitText("Created session")
            assertEquals(path, created?.cwd)

            move(3, 1)
            awaitText(firstLine)
            click(22, 0)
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
                            "Sessions", false, "Show archived", false, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {},
                            {}, {}, {}, null,
                        )
                    }
                    renderer.Overlays()
                }
            }
            sendMouseEvent(MouseEvent(14, 1, MouseEvent.Type.Motion))
            val popup = awaitText("/flip-path/")
            assertTrue(popup.lines()[1].startsWith("/flip-path/ "), popup)
            assertTrue(popup.lines()[1].endsWith("[+]"), popup)
            assertTrue(popup.lines()[0].startsWith("            Sessions"), popup)

            hostWidth = PanelWidth + 1
            inset = 0
            val noRoom = awaitText("[+]", absent = "/flip-path/")
            assertTrue(noRoom.lines()[1].startsWith(" ▾ No directory"), noRoom)
        }
    }

    test("panel filters are independent and a new session in the null directory keeps its exact key") {
        var archived by mutableStateOf(false)
        var scheduled by mutableStateOf(false)
        var panelMounted by mutableStateOf(true)
        var created by mutableStateOf(emptyList<String?>())
        var panelActions by mutableStateOf(emptyList<String>())
        runMosaicTest {
            val first = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(8)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        if (panelMounted) {
                            renderer.Panel(
                                rows = listOf(groupHeader()),
                                title = "Sessions",
                                showArchived = archived,
                                showArchivedLabel = "Show archived",
                                showScheduled = scheduled,
                                onShowArchived = { archived = it },
                                onShowScheduled = { scheduled = it },
                                onNewSession = { panelActions += "new" },
                                onToggleGroup = {},
                                onNewInGroup = { created += it.cwd },
                                onLimit = {},
                                onOpen = {},
                                onContextMenu = { _, _ -> },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                            )
                        } else {
                            Text("Panel closed")
                        }
                        Text("Created: ${created.size}  New: ${panelActions.size}")
                    }
                    renderer.Overlays()
                }
            }
            assertTrue(first.lineSequence().first().contains("[+][…]"), first)
            assertFalse(first.lineSequence().first().contains("↻"), first)
            assertFalse(first.lineSequence().first().contains("—"), first)
            assertTrue(first.lineSequence().drop(1).first().endsWith("[+]"), first)

            click(22, 0)
            awaitText("[ ] Show archived")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("[+][…]", absent = "Show archived")
            assertTrue(archived)
            assertFalse(scheduled)
            click(22, 0)
            val archivedMenu = awaitText("[x] Show archived")
            assertTrue("[ ] Show scheduled" in archivedMenu, archivedMenu)
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("[+][…]", absent = "Show scheduled")
            assertTrue(archived && scheduled)

            click(19, 0)
            click(22, 1)
            awaitText("Created: 1  New: 1")
            assertEquals(listOf("new"), panelActions)
            assertEquals(listOf<String?>(null), created)

            click(22, 0)
            awaitText("[x] Show archived")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("[+][…]", absent = "Show archived")
            assertFalse(archived)
            assertTrue(scheduled)
            click(22, 0)
            awaitText("[x] Show scheduled")
            panelMounted = false
            awaitText("Panel closed", absent = "Show archived")
        }
    }

    test("session rows indent twice; pointer and keyboard menus retain the exact target") {
        var context by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
        val opened = mutableListOf<AgentId>()
        val renamed = mutableListOf<AgentId>()
        val firstRow = sessionRow(4, "First", selected = true)
        val secondRow = sessionRow(
            5,
            "Second",
            lifecycle = SessionLifecycle.Archived(Instant.parse("2026-09-08T10:02:03Z")),
        ).let {
            it.copy(entry = it.entry.copy(runnerKind = SessionRunnerKind.Acp))
        }
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(12)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = PanelWidth)
                    Row {
                        renderer.Panel(
                            rows = listOf(groupHeader(), firstRow, secondRow, SessionGroupRow.Limit(null, 7), SessionGroupRow.Limit(null, null)),
                            title = "Sessions", showArchived = true, showArchivedLabel = "Show archived", showScheduled = false,
                            onShowArchived = {}, onShowScheduled = {},
                            onNewSession = {},
                            onToggleGroup = {},
                            onNewInGroup = {},
                            onLimit = {},
                            onOpen = { opened += it.entry.rootAgentId },
                            onContextMenu = { row, origin -> context = row to origin },
                            onToggleEnvironment = {},
                            onNewInEnvironment = {},
                            onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                        )
                        context?.let { (row, origin) ->
                            renderer.ContextMenu(
                                row, origin,
                                onDismiss = { context = null },
                                onRename = { renamed += row.entry.rootAgentId; context = null },
                                onDelete = { context = null },
                                deleteEnabled = true, onCopyId = null, copyIdLabel = "Copy session ID",
                                onSetArchived = { _, _ -> context = null },
                                onSetCompletion = null,
                            )
                        }
                    }
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertTrue(lines[2].startsWith("  [First]"), screen)
            assertTrue(lines[3].startsWith("  [[Archived] Second]"), screen)
            assertTrue(lines[4].startsWith("  Show more (7)"), screen)
            assertTrue(lines[5].startsWith("  Show less"), screen)

            click(9, 3, MouseEvent.Button.Right)
            val menu = awaitText("Unarchive")
            assertTrue("Session #5" in menu && "Status: Archived" in menu && "Runner: ACP" !in menu && "Rename" in menu && "Delete" in menu, menu)
            assertFalse('\u00B7' in menu || "Reopen" in menu || "Complete as successful" in menu, menu)
            assertEquals(secondRow, context?.first)
            assertEquals(IntOffset(7, 0), (context?.second as MosaicCatalogOrigin).clickPosition)
            assertTrue(opened.isEmpty())

            // Rename is first actionable item; its callback closes this exact opening.
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitText("Show more (7)", absent = "Unarchive")
            assertEquals(listOf(secondRow.entry.rootAgentId), renamed)

            click(5, 2)
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.F10, modifiers = KeyboardEvent.ModifierShift))
            val keyboardMenu = awaitText("Session #4")
            assertTrue("Status: Active" in keyboardMenu && "Archive" in keyboardMenu, keyboardMenu)
            assertFalse('\u00B7' in keyboardMenu || "Reopen" in keyboardMenu || "Complete as successful" in keyboardMenu, keyboardMenu)
            assertEquals(listOf(firstRow.entry.rootAgentId), opened)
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
                        title = "Sessions", showArchived = false, showArchivedLabel = "Show archived", showScheduled = false,
                        onShowArchived = {}, onShowScheduled = {},
                        onNewSession = {},
                        onToggleGroup = {},
                        onNewInGroup = {},
                        onLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = {},
                        onNewInEnvironment = {},
                        onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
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
                hasRunning = false,
                environmentId = "local",
                environmentLabel = "local",
                environmentStatus = EnvironmentStatus.Online,
            ),
            SessionGroupRow.Entry(
                cwd = sharedCwd,
                entry = catalogRow(AgentId(10), name = "Local session", environmentId = "local"),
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
                hasRunning = false,
                environmentId = "macbook",
                environmentLabel = "macbook",
                environmentStatus = EnvironmentStatus.Offline,
            ),
            SessionGroupRow.Entry(
                cwd = sharedCwd,
                entry = catalogRow(AgentId(20), name = "Mac session", environmentId = "macbook"),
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
                        title = "Sessions", showArchived = false, showArchivedLabel = "Show archived", showScheduled = false,
                        onShowArchived = {}, onShowScheduled = {},
                        onNewSession = {},
                        onToggleGroup = { toggledGroups += it },
                        onNewInGroup = { createdInGroups += it },
                        onLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = { toggledEnvs += it },
                        onNewInEnvironment = { createdInEnvs += it },
                        onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                    )
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertTrue(lines[2].startsWith(" ▾ app"), screen)
            assertTrue("  [Local session]" in lines[3], screen)
            assertTrue(lines[1].startsWith("▾ local"), screen)
            assertTrue(lines[4].startsWith("▾ macbook (offline)"), screen)
            assertTrue(lines[5].startsWith(" ▾ app"), screen)
            assertTrue("  [Mac session]" in lines[6], screen)
            assertTrue(lines.all { it.length <= 34 }, screen)

            click(lines[1].indexOf("[+]") + 1, 1)
            click(lines[2].indexOf("[+]") + 1, 2)
            click(lines[5].indexOf("[+]") + 1, 5)
            click(2, 4)
            click(2, 5)
            awaitText("▾ macbook (offline)")
        }
        assertEquals(listOf("local"), createdInEnvs)
        assertEquals(listOf("macbook"), toggledEnvs)
        assertEquals(listOf(SessionGroupKey(environmentId = "local", cwd = sharedCwd)), createdInGroups)
        assertEquals(listOf(SessionGroupKey(environmentId = "macbook", cwd = sharedCwd)), toggledGroups)
    }

    test("tasks status-environment-entry rows keep same environment distinct across statuses and toggle independently") {
        val toggledTaskEnvs = mutableListOf<TaskEnvironmentKey>()
        val rows = listOf(
            SessionGroupRow.TaskHeader(TaskSessionStatus.Running, "Running", count = 2),
            SessionGroupRow.TaskEnvironmentHeader(
                status = TaskSessionStatus.Running,
                environmentId = "macbook",
                title = "macbook",
                environmentStatus = EnvironmentStatus.Online,
                expanded = false,
                hasRunning = true,
                taskCount = 1,
            ),
            SessionGroupRow.TaskEnvironmentHeader(
                status = TaskSessionStatus.Running,
                environmentId = "thinkpad",
                title = "thinkpad",
                environmentStatus = EnvironmentStatus.Offline,
                expanded = true,
                hasRunning = true,
                taskCount = 1,
            ),
            SessionGroupRow.Entry(
                cwd = "/home/dev/BuildKodex",
                entry = catalogRow(AgentId(31), name = "Linux task", environmentId = "thinkpad", running = true),
                selected = false,
                environmentId = "thinkpad",
                taskStatus = TaskSessionStatus.Running,
            ),
            SessionGroupRow.TaskHeader(TaskSessionStatus.Idle, "Idle", count = 1),
            SessionGroupRow.TaskEnvironmentHeader(
                status = TaskSessionStatus.Idle,
                environmentId = "macbook",
                title = "macbook",
                environmentStatus = EnvironmentStatus.Online,
                expanded = true,
                hasRunning = false,
                taskCount = 1,
            ),
            SessionGroupRow.Entry(
                cwd = "/Users/dev/BuildKodex",
                entry = catalogRow(AgentId(32), name = "Mac idle task", environmentId = "macbook"),
                selected = true,
                environmentId = "macbook",
                taskStatus = TaskSessionStatus.Idle,
            ),
        )
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(10)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = 34)
                    renderer.Panel(
                        rows = rows,
                        title = "Tasks", showArchived = false, showArchivedLabel = "Show archived", showScheduled = false,
                        onShowArchived = {}, onShowScheduled = {},
                        onNewSession = null,
                        onToggleGroup = {},
                        onNewInGroup = {},
                        onLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = {},
                        onNewInEnvironment = {},
                        onToggleTaskEnvironment = { toggledTaskEnvs += it },
                        onIdleLimit = {}, onRetry = {}, onCollapse = null,
                    )
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertEquals("Running (2)", lines[1].trim())
            assertTrue(Regex("▸ [⠋-⠿]macbook \\(1\\)").containsMatchIn(lines[2]), screen)
            assertFalse("[+]" in lines[2], screen)
            assertTrue(lines[3].startsWith("▾ thinkpad (offline) (1)"), screen)
            assertTrue(Regex("^ \\[[⠋-⠿]Linux task]").containsMatchIn(lines[4]), screen)
            assertEquals("Idle (1)", lines[5].trim())
            assertTrue(lines[6].startsWith("▾ macbook (1)"), screen)
            assertTrue(lines[7].startsWith(" [Mac idle task]"), screen)

            click(2, 2)
            click(2, 6)
            awaitText("Mac idle task")
        }
        assertEquals(
            listOf(
                TaskEnvironmentKey(TaskSessionStatus.Running, "macbook"),
                TaskEnvironmentKey(TaskSessionStatus.Idle, "macbook"),
            ),
            toggledTaskEnvs,
        )
    }

    test("collapsed headers render independent Error badge and panel parameterizes filter label") {
        val rows = listOf(
            SessionGroupRow.EnvironmentHeader("local", "local", EnvironmentStatus.Online, expanded = false, hasRunning = false, directoryCount = 1, hasError = true),
            SessionGroupRow.Header("/repo", "repo", null, expanded = false, hasRunning = false, environmentId = "local", hasError = true),
            SessionGroupRow.TaskEnvironmentHeader(TaskSessionStatus.Error, "local", "local", EnvironmentStatus.Online, expanded = false, hasRunning = false, taskCount = 1, hasError = true),
        )
        runMosaicTest {
            val screen = setContentAndSnapshot {
                TuiPopupHost(Modifier.width(60).height(8)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(columns = 40)
                    renderer.Panel(
                        rows = rows,
                        title = "Subagents", showArchived = true, showArchivedLabel = "Show completed", showScheduled = false,
                        onShowArchived = {}, onShowScheduled = null,
                        onNewSession = null,
                        onToggleGroup = {},
                        onNewInGroup = {},
                        onLimit = {},
                        onOpen = {},
                        onContextMenu = { _, _ -> },
                        onToggleEnvironment = {},
                        onNewInEnvironment = {},
                        onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                    )
                    renderer.Overlays()
                }
            }
            val lines = screen.lines()
            assertTrue("▸ local [Error] (1)" in lines[1], screen)
            assertTrue("▸ repo [Error]" in lines[2], screen)
            assertTrue("▸ local [Error] (1)" in lines[3], screen)
            click(lines[0].indexOf("[…]") + 1, 0)
            val menu = awaitText("[x] Show completed")
            assertFalse("Show archived" in menu, menu)
        }
    }
}

private const val PanelWidth = 24

private fun groupHeader() = SessionGroupRow.Header(
    cwd = null,
    title = "No directory",
    subtitle = null,
    expanded = true,
    hasRunning = false,
)

private fun sessionRow(
    index: Int,
    name: String,
    selected: Boolean = false,
    lifecycle: SessionLifecycle = SessionLifecycle.Active,
    hasError: Boolean = false,
) = SessionGroupRow.Entry(
    null,
    catalogRow(
        AgentId(index),
        name = name,
        lifecycle = lifecycle,
        hasError = hasError,
    ),
    selected,
)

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
