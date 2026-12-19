@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.view.scheduleSessionMenu
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.application.contract.EnvironmentDirectoryState
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.Known
import io.github.stream29.kodex.app.ui.AgentSummaryReader
import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.ui.BrowserDensity
import io.github.stream29.kodex.cli.historyindex.HistoryIndexRowPosition
import io.github.stream29.kodex.cli.historyindex.HistoryIndexRowPresentation
import io.github.stream29.kodex.cli.historyindex.HistoryIndexSide
import io.github.stream29.kodex.cli.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private class FakeHistoryIndexViewModel(window: HistoryIndexWindow) : HistoryIndexViewModel {
    override val window: StateFlow<HistoryIndexWindow> = MutableStateFlow(window)
    override val isActive: Boolean = true
    override fun contains(generation: Long, index: Int): Boolean =
        window.value.generation == generation && index in window.value.indexes
    override fun checkOut(generation: Long, index: Int): Boolean = contains(generation, index)
    override fun close(): Unit = Unit
}

private val sampleSummaries = AgentSummaryReader { id ->
    val title = when (id.value) {
        1 -> "Session one"
        2 -> "Session two"
        11 -> "Build density fix"
        12 -> "Verify anchors"
        else -> "Scaled task row"
    }
    AgentSummary(id, id, Known(null), Known(title), running = false, online = true)
}

private fun sampleFilesState(): EnvironmentFilesState = EnvironmentFilesState(
    location = EnvironmentFilesLocation("env-1", "Local", "/work"),
    expanded = emptySet(),
    directories = mapOf(
        "/work" to EnvironmentDirectoryState.Loaded(
            EnvironmentDirectoryPage(
                directory = "/work",
                parentPath = "/",
                entries = listOf(
                    EnvironmentEntry("src", "/work/src", EnvironmentEntryKind.Directory),
                    EnvironmentEntry("README.md", "/work/README.md", EnvironmentEntryKind.File, sizeBytes = 2048L),
                ),
                truncated = false,
                totalCount = 2,
            ),
        ),
    ),
)

private fun assertHeightNear(expected: Float, actual: Float, label: String, tolerance: Float = 1f) {
    assertTrue(abs(actual - expected) <= tolerance, "$label: expected $expected +/- $tolerance, got $actual")
}

val compactRowsOffscreenTest by testSuite {
    test("schedule menu masks completion and uses the shared summary") {
        val id = AgentId(16)
        val row = ScheduleSessionGroup(id, true, emptyList())
        val summary = AgentSummary(id, id, Known(null), Known("Scheduled root"), running = false,
            durablePosition = io.github.stream29.kodex.rpc.models.AgentStateValue.Completed.Success)
        val menu = scheduleSessionMenu(row, summary, false, "Local", true, null, {}, {}, {})
        kotlin.test.assertEquals("Scheduled root", menu.lines.first())
        kotlin.test.assertFalse(menu.lines.any { "Completed" in it })
    }

    test("buttons, menus, and collapsible tools follow desktop and relaxed density without shrinking larger targets") {
        val heightsByProfile = mutableMapOf<BrowserDensity, Map<String, Rect>>()
        for (profile in listOf(BrowserDensity.Desktop, BrowserDensity.Relaxed)) {
            val measured = mutableMapOf<String, Rect>()
            renderOffscreen(density = Density(1f), profile = profile, width = 600, height = 800) {
                val historyRenderer = rememberComposeHistoryItemRenderer()
                Column(Modifier.width(360.dp)) {
                    CompactTextButton(
                        onClick = {},
                        modifier = Modifier.fillMaxWidth().onGloballyPositioned { measured["button-single"] = it.boundsInRoot() },
                    ) { Text("Single action", Modifier.weight(1f)) }
                    CompactTextButton(
                        onClick = {},
                        modifier = Modifier.fillMaxWidth().onGloballyPositioned { measured["button-multiline"] = it.boundsInRoot() },
                    ) { Text("First line\nSecond line", Modifier.weight(1f)) }
                    CompactTextButton(
                        onClick = {},
                        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                            .onGloballyPositioned { measured["button-tall"] = it.boundsInRoot() },
                    ) { Text("Tall target", Modifier.weight(1f)) }
                    CompactChoiceMenuItem(
                        label = "Single menu option",
                        selected = true,
                        enabled = true,
                        modifier = Modifier.onGloballyPositioned { measured["menu-single"] = it.boundsInRoot() },
                        onClick = {},
                    )
                    CompactChoiceMenuItem(
                        label = "First menu line\nSecond menu line",
                        selected = false,
                        enabled = true,
                        modifier = Modifier.onGloballyPositioned { measured["menu-multiline"] = it.boundsInRoot() },
                        onClick = {},
                    )
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { measured["tool-collapsed"] = it.boundsInRoot() }) {
                        historyRenderer.Collapsed(
                            summary = "Read app/web/renderer/CompactControls.kt",
                            status = "completed",
                            elapsed = 1200.milliseconds,
                            onClick = {},
                        )
                    }
                }
            }
            val minPx = profile.minHeight.value
            val singleButton = assertNotNull(measured["button-single"])
            val multiButton = assertNotNull(measured["button-multiline"])
            val tallButton = assertNotNull(measured["button-tall"])
            val singleMenu = assertNotNull(measured["menu-single"])
            val multiMenu = assertNotNull(measured["menu-multiline"])
            val collapsedTool = assertNotNull(measured["tool-collapsed"])

            assertEquals(minPx.roundToInt(), singleButton.height.roundToInt(), "button-single $profile")
            assertEquals(minPx.roundToInt(), singleMenu.height.roundToInt(), "menu-single $profile")
            assertEquals(40, tallButton.height.roundToInt(), "button-tall $profile must not shrink")
            assertTrue(multiButton.height > singleButton.height, "button-multiline $profile must grow naturally")
            assertTrue(multiMenu.height > singleMenu.height, "menu-multiline $profile must grow naturally")
            assertTrue(collapsedTool.height >= minPx, "tool-collapsed $profile >= $minPx, got ${collapsedTool.height}")
            heightsByProfile[profile] = measured
        }
        val desktopTool = heightsByProfile.getValue(BrowserDensity.Desktop).getValue("tool-collapsed")
        val relaxedTool = heightsByProfile.getValue(BrowserDensity.Relaxed).getValue("tool-collapsed")
        assertTrue(desktopTool.height < relaxedTool.height, "desktop tool ${desktopTool.height} < relaxed ${relaxedTool.height}")
        assertEquals(32, relaxedTool.height.roundToInt(), "relaxed collapsed tool height")
    }

    test("tasks and sessions lists apply shared spacing, single-line bounds, and natural two-line task growth") {
        val sessionsRows = listOf(
            SessionGroupRow.EnvironmentHeader(
                environmentId = "env-1",
                title = "Local",
                status = EnvironmentStatus.Online,
                expanded = true,
                hasRunning = false,
                directoryCount = 1,
            ),
            SessionGroupRow.Header(
                cwd = "/work/project",
                title = "project",
                subtitle = null,
                expanded = true,
                hasRunning = false,
                environmentId = "env-1",
                environmentStatus = EnvironmentStatus.Online,
            ),
            SessionGroupRow.Entry(
                cwd = "/work/project",
                agentId = AgentId(1),
                selected = false,
                environmentId = "env-1",
                taskStatus = null,
            ),
            SessionGroupRow.Entry(
                cwd = "/work/project",
                agentId = AgentId(2),
                selected = true,
                environmentId = "env-1",
                taskStatus = null,
            ),
        )
        val tasksRows = listOf(
            SessionGroupRow.TaskHeader(TaskSessionStatus.Running, "Running", count = 2),
            SessionGroupRow.TaskEnvironmentHeader(
                status = TaskSessionStatus.Running,
                environmentId = "env-1",
                title = "Local",
                environmentStatus = EnvironmentStatus.Online,
                expanded = true,
                memberIds = listOf(AgentId(11), AgentId(12)),
            ),
            SessionGroupRow.Entry(
                cwd = "/work/project",
                agentId = AgentId(11),
                selected = false,
                environmentId = "env-1",
                taskStatus = TaskSessionStatus.Running,
            ),
            SessionGroupRow.Entry(
                cwd = "/work/project",
                agentId = AgentId(12),
                selected = false,
                environmentId = "env-1",
                taskStatus = TaskSessionStatus.Running,
            ),
        )

        val taskHeadingHeights = mutableMapOf<BrowserDensity, Float>()
        for (profile in listOf(BrowserDensity.Desktop, BrowserDensity.Relaxed)) {
            val sessionBounds = mutableMapOf<String, Rect>()
            val taskBounds = mutableMapOf<String, Rect>()
            renderOffscreen(density = Density(1f), profile = profile, width = 700, height = 700) {
                val sessionsRenderer = rememberComposeSessionGroupsRenderer()
                val tasksRenderer = rememberComposeSessionGroupsRenderer()
                Column {
                    CompositionLocalProvider(LocalAgentSummaryReader provides sampleSummaries, LocalCompactRowBoundsObserver provides { key, rect -> sessionBounds[key] = rect }) {
                        Box(Modifier.width(300.dp).height(300.dp)) {
                            sessionsRenderer.Panel(
                                rows = sessionsRows,
                                title = "Sessions",
                                showArchived = false,
                                showArchivedLabel = "Show archived",
                                showScheduled = false,
                                onShowArchived = {},
                                onShowScheduled = {},
                                onNewSession = {},
                                onToggleGroup = {},
                                onNewInGroup = {},
                                onLimit = {},
                                onOpen = {},
                                onContextMenu = { _, _ -> },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleTaskEnvironment = {},
                                onIdleLimit = {},
                                onRetry = {},
                                onCollapse = {},
                            )
                        }
                    }
                    CompositionLocalProvider(LocalAgentSummaryReader provides sampleSummaries, LocalCompactRowBoundsObserver provides { key, rect -> taskBounds[key] = rect }) {
                        Box(Modifier.width(300.dp).height(340.dp)) {
                            tasksRenderer.Panel(
                                rows = tasksRows,
                                title = "Tasks",
                                showArchived = false,
                                showArchivedLabel = "Show archived",
                                showScheduled = false,
                                onShowArchived = {},
                                onShowScheduled = {},
                                onNewSession = {},
                                onToggleGroup = {},
                                onNewInGroup = {},
                                onLimit = {},
                                onOpen = {},
                                onContextMenu = { _, _ -> },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleTaskEnvironment = {},
                                onIdleLimit = {},
                                onRetry = {},
                                onCollapse = {},
                            )
                        }
                    }
                }
            }

            val minPx = profile.minHeight.value
            val spacingPx = profile.itemSpacing.value

            val dirHeader = assertNotNull(sessionBounds["header:5:env-1:path:/work/project"], "dirHeader $profile")
            val session1 = assertNotNull(sessionBounds["entry:1"], "session1 $profile")
            val session2 = assertNotNull(sessionBounds["entry:2"], "session2 $profile")
            assertEquals(minPx.roundToInt(), dirHeader.height.roundToInt(), "dirHeader height $profile")
            assertEquals(minPx.roundToInt(), session1.height.roundToInt(), "session1 height $profile")
            assertEquals(minPx.roundToInt(), session2.height.roundToInt(), "session2 height $profile")
            assertEquals(spacingPx.roundToInt(), (session2.top - session1.bottom).roundToInt(), "sessions spacing $profile")
            assertEquals((minPx + spacingPx).roundToInt(), (session2.top - session1.top).roundToInt(), "sessions step $profile")

            val taskHeading = assertNotNull(taskBounds["task-heading:Running"], "taskHeading $profile")
            val taskEnvHeader = assertNotNull(taskBounds["taskEnv:Running:env-1"], "taskEnvHeader $profile")
            val task1 = assertNotNull(taskBounds["entry:11"], "task1 $profile")
            val task2 = assertNotNull(taskBounds["entry:12"], "task2 $profile")
            taskHeadingHeights[profile] = taskHeading.height
            assertEquals((minPx + 1f).roundToInt(), taskEnvHeader.height.roundToInt(), "taskEnvHeader height $profile")
            val expectedTwoLine = if (profile == BrowserDensity.Desktop) 37.5f else 41.5f
            assertHeightNear(expectedTwoLine, task1.height, "two-line task1 $profile", tolerance = 1.5f)
            assertTrue(task1.height > 32f, "two-line task1 $profile must never be crushed to 26dp")
            assertEquals(spacingPx.roundToInt(), (task2.top - task1.bottom).roundToInt(), "tasks spacing $profile")
        }
        val headingDelta = taskHeadingHeights.getValue(BrowserDensity.Relaxed) -
            taskHeadingHeights.getValue(BrowserDensity.Desktop)
        assertHeightNear(4f, headingDelta, "TaskGroupHeading top padding 8dp vs 4dp delta")
    }

    test("history index and files lists enforce density bounds, spacing, and keep 38dp files header") {
        val window = HistoryIndexWindow(
            generation = 1L,
            entries = listOf(
                HistoryIndexEntry(1, HistoryIndexEntryKind.UserMessage, "First prompt"),
                HistoryIndexEntry(2, HistoryIndexEntryKind.AssistantFinal, "Subagent reply"),
            ),
        )
        val filesState = sampleFilesState()
        for (profile in listOf(BrowserDensity.Desktop, BrowserDensity.Relaxed)) {
            val observed = mutableMapOf<String, Rect>()
            val indexRows = mutableMapOf<Int, Rect>()
            val viewModel = FakeHistoryIndexViewModel(window)
            renderOffscreen(density = Density(1f), profile = profile, width = 700, height = 700) {
                val historyIndexRenderer = rememberComposeHistoryIndexRenderer()
                CompositionLocalProvider(LocalAgentSummaryReader provides sampleSummaries, LocalCompactRowBoundsObserver provides { key, rect -> observed[key] = rect }) {
                    Column {
                        Box(Modifier.width(300.dp).height(220.dp)) {
                            historyIndexRenderer.List(viewModel, window, parentRowCount = 0) { scope ->
                                scope.Rows(window) { index ->
                                    val target = HistoryIndexTarget(viewModel, 1L, index, 0L)
                                    val interaction = historyIndexRenderer.rememberInteraction(target, HistoryIndexSide.Right)
                                    Box(Modifier.fillMaxWidth().onGloballyPositioned { indexRows[index] = it.boundsInRoot() }) {
                                        historyIndexRenderer.Row(
                                            interaction = interaction,
                                            presentation = HistoryIndexRowPresentation("Entry $index", HistoryIndexRowPosition.Middle),
                                            onHoverChanged = {},
                                            onOpenMenu = {},
                                            onEnterChild = if (index == 2) ({}) else null,
                                        )
                                    }
                                }
                            }
                        }
                        Box(Modifier.width(300.dp).height(260.dp)) {
                            EnvironmentFilesPane(
                                state = filesState,
                                selectedFile = null,
                                environmentStatus = EnvironmentStatus.Online,
                                onBrowse = {},
                                onCollapse = {},
                                onToggleDirectory = {},
                                onRefreshDirectory = {},
                                onOpenFile = {},
                                controlInset = 0.dp,
                            )
                        }
                    }
                }
            }

            val minPx = profile.minHeight.value
            val spacingPx = profile.itemSpacing.value

            val index1 = assertNotNull(indexRows[1], "indexRow 1 $profile")
            val index2 = assertNotNull(indexRows[2], "indexRow 2 $profile")
            val popupOuter1 = assertNotNull(observed["sidebar-popup-row:History index 1"], "popupOuter 1 $profile")
            val popupInner1 = assertNotNull(observed["sidebar-popup-row-inner:History index 1"], "popupInner 1 $profile")
            assertEquals(minPx.roundToInt(), index1.height.roundToInt(), "indexRow 1 height $profile")
            assertEquals(minPx.roundToInt(), index2.height.roundToInt(), "indexRow 2 with Enter height $profile")
            assertEquals(minPx.roundToInt(), popupOuter1.height.roundToInt(), "popupOuter 1 height $profile")
            assertEquals(minPx.roundToInt(), popupInner1.height.roundToInt(), "popupInner 1 height $profile")
            assertEquals(spacingPx.roundToInt(), (index2.top - index1.bottom).roundToInt(), "history index spacing $profile")

            val filesHeader = assertNotNull(observed["files-header"], "files-header $profile")
            val dirRow = assertNotNull(observed["files-entry:/work/src"], "files dir $profile")
            val fileRow = assertNotNull(observed["files-entry:/work/README.md"], "files file $profile")
            assertTrue(filesHeader.height >= 38f, "files-header $profile must stay >= 38dp, got ${filesHeader.height}")
            assertEquals(minPx.roundToInt(), dirRow.height.roundToInt(), "files dir height $profile")
            assertEquals(minPx.roundToInt(), fileRow.height.roundToInt(), "files file height $profile")
            assertEquals(spacingPx.roundToInt(), (fileRow.top - dirRow.bottom).roundToInt(), "files spacing $profile")
        }
    }

    test("enlarged font scale expands compact rows naturally without clipping to desktop minimum height") {
        val base = mutableMapOf<String, Rect>()
        val scaled = mutableMapOf<String, Rect>()
        val filesState = sampleFilesState()
        val taskEntry = SessionGroupRow.Entry(
            cwd = "/work/project",
            agentId = AgentId(21),
            selected = false,
            environmentId = "env-1",
            taskStatus = TaskSessionStatus.Running,
        )
        for ((fontScale, target) in listOf(1f to base, 1.5f to scaled)) {
            renderOffscreen(density = Density(1f, fontScale), profile = BrowserDensity.Desktop, width = 600, height = 900) {
                val historyRenderer = rememberComposeHistoryItemRenderer()
                val groupsRenderer = rememberComposeSessionGroupsRenderer()
                CompositionLocalProvider(LocalAgentSummaryReader provides sampleSummaries, LocalCompactRowBoundsObserver provides { key, rect -> target[key] = rect }) {
                    Column(Modifier.width(340.dp)) {
                        CompactTextButton(
                            onClick = {},
                            modifier = Modifier.fillMaxWidth().onGloballyPositioned { target["button"] = it.boundsInRoot() },
                        ) { Text("Compact button", Modifier.weight(1f)) }
                        CompactChoiceMenuItem(
                            label = "Menu choice",
                            selected = false,
                            enabled = true,
                            modifier = Modifier.onGloballyPositioned { target["menu"] = it.boundsInRoot() },
                            onClick = {},
                        )
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { target["tool"] = it.boundsInRoot() }) {
                            historyRenderer.Collapsed(
                                summary = "Read file",
                                status = "completed",
                                elapsed = 500.milliseconds,
                                onClick = {},
                            )
                        }
                        Box(Modifier.width(300.dp).height(180.dp)) {
                            groupsRenderer.Panel(
                                rows = listOf(taskEntry),
                                title = "Tasks",
                                showArchived = false,
                                showArchivedLabel = "Show archived",
                                showScheduled = false,
                                onShowArchived = {},
                                onShowScheduled = {},
                                onNewSession = null,
                                onToggleGroup = {},
                                onNewInGroup = {},
                                onLimit = {},
                                onOpen = {},
                                onContextMenu = { _, _ -> },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleTaskEnvironment = {},
                                onIdleLimit = {},
                                onRetry = {},
                                onCollapse = null,
                            )
                        }
                        Box(Modifier.width(300.dp).height(260.dp)) {
                            EnvironmentFilesPane(
                                state = filesState,
                                selectedFile = null,
                                environmentStatus = EnvironmentStatus.Online,
                                onBrowse = {},
                                onCollapse = {},
                                onToggleDirectory = {},
                                onRefreshDirectory = {},
                                onOpenFile = {},
                                controlInset = 0.dp,
                            )
                        }
                    }
                }
            }
        }
        for (key in listOf("button", "menu", "tool", "entry:21", "files-entry:/work/README.md")) {
            val baseHeight = assertNotNull(base[key], "base $key").height
            val scaledHeight = assertNotNull(scaled[key], "scaled $key").height
            assertTrue(scaledHeight > baseHeight, "$key must grow at 1.5x fontScale ($scaledHeight > $baseHeight)")
            assertTrue(scaledHeight > 26f, "$key must exceed 26dp floor at 1.5x fontScale ($scaledHeight)")
        }
    }
}
