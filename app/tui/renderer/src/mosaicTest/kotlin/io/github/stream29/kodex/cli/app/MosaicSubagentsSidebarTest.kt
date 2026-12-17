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
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionGroup
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.sessioncatalog.catalogRow
import io.github.stream29.kodex.cli.sessioncatalog.rememberMosaicSessionGroupsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val mosaicSubagentsSidebarTest by testSuite {
    test("shares the task panel, admits only child rows, and routes menu, filters and pagination") {
        val root = AgentId(1)
        val row = catalogRow(
            AgentId(2),
            "Child work",
            environmentId = "internal-host",
            isChild = true,
            hasError = true,
            running = true,
        )
        val finished = catalogRow(
            AgentId(3),
            "Finished child",
            isChild = true,
            completion = AgentStateValue.Completed.Success,
        )
        val ready = SubagentsSidebarState.Ready(
            root,
            catalogRow(root, "Parent sentinel"),
            listOf(TaskSessionGroup(TaskSessionStatus.Idle, listOf(row, finished))),
            idleLimit = 45,
            hiddenIdleCount = 4,
        )
        val model = SidebarFixture(ready)
        val copies = mutableListOf<String>()
        var collapsed by mutableStateOf(false)
        runMosaicTest {
            state.size.value = Terminal.Size(84, 22)
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(84).height(22)) {
                    if (collapsed) Text("Panel closed") else {
                        val renderer = rememberMosaicSessionGroupsRenderer(34, collapseOnEscape = false)
                        Box(Modifier.width(34).height(22)) {
                            MosaicSubagentsSidebar(model, 34, renderer, { collapsed = true }, { throw it }) {
                                copies += terminalClipboardControlSequence(it.value.toString())
                            }
                        }
                        renderer.Overlays()
                    }
                }
            }
            val screen = subagentsScreen("Child work")
            assertTrue("Idle (2)" in screen && "Unknown" in screen && "[Error]" in screen && "[Completed]" in screen, screen)
            assertFalse("Parent sentinel" in screen || "internal-host" in screen || "[Archived]" in screen, screen)
            clickSubagent(screen, "Child work", MouseEvent.Button.Right)
            val menu = subagentsScreen("Copy agent ID")
            assertTrue("Agent #2" in menu && "Status: Open, Running, Error" in menu && "Complete as failed" in menu, menu)
            assertFalse('\u00B7' in menu, menu)
            assertFalse("Rename" in menu || "Delete" in menu || "Archive" in menu || "Unarchive" in menu || "Stop" in menu, menu)
            clickSubagent(menu, "Copy agent ID")
            subagentsScreen("Child work", absent = "Copy agent ID")
            assertEquals(listOf("\u001B]52;c;Mg==\u0007"), copies)

            clickSubagent(subagentsScreen("Child work"), "Child work", MouseEvent.Button.Right)
            clickSubagent(subagentsScreen("Complete as failed"), "Complete as failed")
            subagentsScreen("Child work", absent = "Complete as failed")
            assertEquals(listOf<Pair<AgentId, AgentCompletionOutcome?>>(row.rootAgentId to AgentCompletionOutcome.Failure), model.completions)

            clickSubagent(subagentsScreen("Child work"), "Child work")
            subagentsScreen("Child work", ready = { model.opened.isNotEmpty() })
            assertEquals(listOf(row.rootAgentId), model.opened)
            clickSubagent(subagentsScreen("Show more (4)"), "Show more (4)")
            clickSubagent(subagentsScreen("Show less"), "Show less")
            assertEquals(listOf(true, false), model.pages)

            clickSubagent(subagentsScreen("[…]"), "[…]")
            val options = subagentsScreen("Show completed")
            assertTrue("[x] Show completed" in options, options)
            assertFalse("Show archived" in options || "Show scheduled" in options, options)
            clickSubagent(options, "Show completed")
            subagentsScreen("Child work", absent = "Finished child")
            assertFalse(model.includeCompleted.value)

            sendKeyEvent(KeyboardEvent(27))
            subagentsScreen("Child work")
            assertFalse(collapsed)
            clickSubagent(subagentsScreen("[—]"), "[—]")
            subagentsScreen("Panel closed")
            assertEquals(listOf(true, false), model.visibility)
        }
    }

    test("renders independent Awaiting reply and Awaiting event badges on subagent rows") {
        val waiting = catalogRow(
            AgentId(4),
            "Waiting child",
            isChild = true,
            hasPendingAsk = true,
            awaitingEvent = true,
        )
        val model = SidebarFixture(
            SubagentsSidebarState.Ready(
                AgentId(1),
                null,
                listOf(TaskSessionGroup(TaskSessionStatus.AwaitingReply, listOf(waiting))),
            ),
        )
        runMosaicTest {
            state.size.value = Terminal.Size(96, 20)
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(96).height(20)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(56, collapseOnEscape = false)
                    Box(Modifier.width(56).height(20)) {
                        MosaicSubagentsSidebar(model, 56, renderer, {}, { throw it })
                    }
                    renderer.Overlays()
                }
            }
            val screen = subagentsScreen("Waiting child")
            assertTrue("[Awaiting reply] [Awaiting event] Waiting child" in screen, screen)
            assertFalse("[Archived]" in screen || "[Scheduled]" in screen, screen)
        }
    }

    test("renders retry without losing rows and keeps keyboard menu navigation available") {
        val row = catalogRow(AgentId(2), "Child work", isChild = true)
        val model = SidebarFixture(SubagentsSidebarState.Ready(
            AgentId(1), null, listOf(TaskSessionGroup(TaskSessionStatus.Idle, listOf(row))),
            failure = SubagentsSidebarState.Failed("Read interrupted"),
        ))
        runMosaicTest {
            state.size.value = Terminal.Size(84, 22)
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(84).height(22)) {
                    val renderer = rememberMosaicSessionGroupsRenderer(32, collapseOnEscape = false)
                    MosaicSubagentsSidebar(model, 32, renderer, {}, { throw it })
                    renderer.Overlays()
                }
            }
            val failed = subagentsScreen("Retry")
            assertTrue("Read interrupted" in failed && "Child work" in failed, failed)
            clickSubagent(failed, "Retry")
            assertEquals(1, model.retries)
            clickSubagent(subagentsScreen("Child work"), "Child work", MouseEvent.Button.Right)
            subagentsScreen("Complete as successful")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.End))
            withTimeoutOrNull(100) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(13))
            subagentsScreen("Child work", absent = "Complete as failed")
            assertEquals(listOf<Pair<AgentId, AgentCompletionOutcome?>>(row.rootAgentId to AgentCompletionOutcome.Failure), model.completions)
        }
    }
}

private class SidebarFixture(private val ready: SubagentsSidebarState.Ready) : SubagentsSidebarViewModel {
    override val state = MutableStateFlow<SubagentsSidebarState>(ready)
    override val environments = MutableStateFlow(emptyList<EnvironmentDescriptor>())
    override val includeCompleted = MutableStateFlow(true)
    val visibility = mutableListOf<Boolean>()
    val pages = mutableListOf<Boolean>()
    val opened = mutableListOf<AgentId>()
    val completions = mutableListOf<Pair<AgentId, AgentCompletionOutcome?>>()
    var retries = 0
    override fun setVisible(visible: Boolean) { visibility += visible }
    override fun retry() { retries++ }
    override fun setIncludeCompleted(enabled: Boolean) {
        includeCompleted.value = enabled
        state.value = ready.copy(includeCompleted = enabled, groups = ready.groups.map { group ->
            group.copy(rows = group.rows.filter { enabled || it.completion == null })
        })
    }
    override fun showMoreIdle() { pages += true }
    override fun showLessIdle() { pages += false }
    override fun toggleEnvironment(key: TaskEnvironmentKey) = error("Unexpected environment change: $key")
    override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
        assertEquals(from, state.value)
        opened += target
        return true
    }
    override suspend fun setCompletion(from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?) {
        assertEquals(from, state.value)
        completions += target to outcome
    }
}

private suspend fun TestMosaic<String>.clickSubagent(
    screen: String, text: String, button: MouseEvent.Button = MouseEvent.Button.Left,
) {
    val row = screen.lines().indexOfFirst { text in it }
    assertTrue(row >= 0, screen)
    val column = screen.lines()[row].indexOf(text) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, button))
    withTimeoutOrNull(100) { awaitSnapshot() }
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
    withTimeoutOrNull(100) { awaitSnapshot() }
}

private suspend fun TestMosaic<String>.subagentsScreen(
    text: String, absent: String? = null, ready: () -> Boolean = { true },
): String {
    var screen = ""
    repeat(10) {
        screen = withTimeoutOrNull(100) { awaitSnapshot() } ?: draw().render(AnsiLevel.NONE, false)
        if (text in screen && (absent == null || absent !in screen) && ready()) return screen
    }
    error("Expected '$text' without '$absent':\n$screen")
}
