package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.PasteEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Color
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.schedules.ScheduleDirectoryGroup
import io.github.stream29.kodex.app.schedules.ScheduleEnvironmentGroup
import io.github.stream29.kodex.app.schedules.ScheduleItem
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.ScheduleMutation
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.app.terminalClipboardControlSequence
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val mosaicSchedulesCatalogTest by testSuite {
    test("schedule heading focus underlines the colored environment and inverts the directory") {
        val catalog = RecordingSchedulesCatalog(group(1, "Planning", schedule(10, "Morning check")))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            setContentAndSnapshot { CatalogScene(catalog) }
            withTimeoutOrNull(100) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(9)) // Environment
            var environment = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { "▾ Unknown" in it }
            repeat(8) {
                if ("\u001B[4m" in environment || ";4m" in environment) return@repeat
                withTimeoutOrNull(100) { awaitSnapshot() }
                environment = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { "▾ Unknown" in it }
            }
            assertTrue("\u001B[4m" in environment || ";4m" in environment, environment)
            assertFalse("\u001B[7m" in environment || ";7m" in environment, environment)

            sendKeyEvent(KeyboardEvent(9)) // Directory
            var directory = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { "/workspace" in it }
            repeat(8) {
                if ("\u001B[7m" in directory || ";7m" in directory) return@repeat
                withTimeoutOrNull(100) { awaitSnapshot() }
                directory = draw().render(AnsiLevel.TRUECOLOR, false).lines().single { "/workspace" in it }
            }
            assertTrue("\u001B[7m" in directory || ";7m" in directory, directory)
            assertFalse("\u001B[4m" in directory, directory)
        }
    }

    test("renders ordered groups and entries, collapses, filters, and opens the exact target") {
        val first = schedule(10, "Earlier trigger")
        val second = schedule(11, "Later trigger", cron = "0 9 * * *")
        val other = schedule(12, "Other trigger")
        val release = group(1, "Release", first, second).copy(running = true, hasPendingAsk = true, environmentOnline = false)
        val archived = group(2, "Old project", other).copy(completionStatus = AgentCompletionOutcome.Failure)
        val catalog = RecordingSchedulesCatalog(release, archived)
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            for (label in listOf("Schedules", "Unknown", "/workspace", "Release", "Once", "Daily 09:00", "Awaiting reply", "Offline")) {
                assertTrue(label in screen, screen)
            }
            val lines = screen.lines()
            val titleRow = lines.indexOfFirst { "Earlier trigger" in it }
            assertTrue(titleRow >= 0 && titleRow < lines.indexOfFirst { "Later trigger" in it }, screen)
            assertTrue(scheduleTriggerTimeLabel(first.nextTriggerAt) in screen, screen)
            assertTrue(lines.first { "Release" in it }.contains(Regex("[⠋-⠿]Release")), screen)
            assertFalse("Awaiting reply" in lines.drop(titleRow).joinToString("\n"), screen)
            assertFalse("Other trigger" in screen, screen)

            assertFalse("internal-workstation" in screen, screen)
            clickText(screen, "Unknown")
            clickText(awaitText("▸ Unknown", absent = "Release"), "Unknown")
            clickText(awaitText("Release"), "/workspace")
            clickText(awaitText("▸ /workspace", absent = "Release"), "/workspace")
            clickText(awaitText("Release"), "[▾]")
            val collapsed = awaitText("[▸ (2)]")
            assertFalse("Earlier trigger" in collapsed || "Later trigger" in collapsed, collapsed)
            clickText(collapsed, "[▸ (2)]")
            clickText(awaitText("Later trigger"), "Later trigger")
            awaitText("Later trigger", ready = { catalog.opened.isNotEmpty() })
            assertEquals(listOf(release.rootAgentId), catalog.opened)

            assertFalse("Show archived" in screen, screen)
            clickText(awaitText("[…]"), "[…]")
            clickText(awaitText("Show archived"), "Show archived")
            val filtered = awaitText("Other trigger")
            assertTrue("Failed" in filtered, filtered)
            assertTrue(catalog.state.value.showArchived)
            clickText(filtered, "Old project", MouseEvent.Button.Right)
            val failed = awaitText("Reopen")
            assertTrue("Environment: Unknown" in failed, failed)
            assertFalse("Complete as successful" in failed, failed)
        }
    }

    test("multiple sessions share the same directory and session menu while retaining exact ids") {
        val builtIn = group(8, "Planning", schedule(10, "Morning check"))
        val profile = group(9, "Review", schedule(11, "Evening check"))
        val catalog = RecordingSchedulesCatalog(builtIn, profile)
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            assertEquals(1, screen.lineSequence().count { "/workspace" in it })
            assertFalse("ACP" in screen, screen)
            clickText(screen, "[▾]")
            val collapsed = awaitText("[▸ (1)]", absent = "Morning check")
            assertTrue("Evening check" in collapsed)
            clickText(collapsed, "Evening check")
            clickText(awaitText("Review"), "Review", MouseEvent.Button.Right)
            clickText(awaitText("Rename"), "Rename")
            awaitText("Review", absent = "Rename", ready = { catalog.renamed.isNotEmpty() })
            assertEquals(listOf(profile.rootAgentId), catalog.opened)
            assertEquals(listOf(profile.rootAgentId), catalog.renamed)

            clickText(awaitText("Planning"), "Planning", MouseEvent.Button.Right)
            clickText(awaitText("Rename"), "Complete as successful")
            awaitText("Planning", absent = "Rename", ready = { catalog.completions.isNotEmpty() })
            assertEquals(listOf<Pair<AgentId, AgentCompletionOutcome?>>(builtIn.rootAgentId to AgentCompletionOutcome.Success), catalog.completions)
            clickText(awaitText("Review"), "Review", MouseEvent.Button.Right)
            clickText(awaitText("Rename"), "Delete")
            awaitText("Review", absent = "Rename", ready = { catalog.requestedDelete.isNotEmpty() })
            assertEquals(listOf(profile.rootAgentId), catalog.requestedDelete)
        }
    }

    test("copies the raw session number and keeps disabled Delete visibly destructive") {
        val session = group(8, "Planning", schedule(10, "Morning check"))
        val catalog = RecordingSchedulesCatalog(session)
        val copies = mutableListOf<Pair<String, String>>()
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot {
                CatalogScene(catalog, deleteEnabled = { false }) { text, toast ->
                    copies += terminalClipboardControlSequence(text) to toast
                }
            }
            clickText(screen, "Planning", MouseEvent.Button.Right)
            val menu = awaitText("Copy session ID")
            val colored = draw().render(AnsiLevel.TRUECOLOR, false)
            assertTrue(colored.lines().any { "38;2;171;31;47" in it && "Delete" in it }, colored)
            clickText(menu, "Delete")
            awaitText("Copy session ID")
            assertTrue(catalog.requestedDelete.isEmpty())
            clickText(menu, "Copy session ID")
            awaitText("Planning", absent = "Copy session ID", ready = { copies.isNotEmpty() })
            assertEquals(listOf("\u001B]52;c;OA==\u0007" to "Session ID copied"), copies)
        }
    }

    test("row menu opens a root-level editor, validates modes, and sends only changed fields") {
        val entry = schedule(16, "Send reminder")
        val catalog = RecordingSchedulesCatalog(group(3, "Planning", entry))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            clickText(screen, "Send reminder", MouseEvent.Button.Right)
            val menu = awaitText("Edit…")
            assertFalse("Rename" in menu, menu)
            clickText(menu, "Edit…")
            val editor = awaitText("Edit schedule")
            assertTrue("ISO-8601 instant" in editor && entry.nextTriggerAt.toString() in editor, editor)
            clickText(editor, "[One-shot at]")
            clickText(awaitText("Delay seconds"), "Delay seconds")
            val invalidDelay = awaitText("positive whole number")
            clickText(invalidDelay, "[Save]")
            assertTrue(catalog.updated.isEmpty())
            clickText(invalidDelay, "[Delay seconds]")
            clickText(awaitText("One-shot at"), "Cron")
            val invalidCron = awaitText("must not be blank")
            assertTrue("Cron expression" in invalidCron && "backend time zone" in invalidCron, invalidCron)
            val lines = invalidCron.lines()
            assertEquals(1, lines.count { it.trim() == "Cron expression" }, invalidCron)
            val cronLabelRow = lines.indexOfLast { it.trim() == "Cron expression" }
            assertTrue(cronLabelRow >= 0 && lines[cronLabelRow + 1].isBlank(), invalidCron)
            click(lines[cronLabelRow].indexOf("Cron expression") + 1, cronLabelRow + 1)
            awaitText("Cron expression")
            sendPasteEvent(PasteEvent("0 9 * * *"))
            clickText(awaitText("0 9 * * *"), "[Save]")
            awaitText("Send reminder", absent = "Edit schedule")
            assertEquals(listOf(ScheduleUpdate(16, ScheduleTriggerSpec.Cron("0 9 * * *"), null)), catalog.updated)

            catalog.replace(group(3, "Planning", entry.copy(cron = "0 9 * * *")))
            clickText(awaitText("Daily 09:00"), "Send reminder", MouseEvent.Button.Right)
            clickText(awaitText("Edit…"), "Edit…")
            clickText(awaitText("backend time zone"), "[Cron]")
            clickText(awaitText("One-shot at"), "One-shot at")
            clickText(awaitText("ISO-8601 instant"), "[Save]")
            awaitText("Send reminder", absent = "Edit schedule")
            assertEquals(ScheduleUpdate(16, ScheduleTriggerSpec.At(entry.nextTriggerAt), null), catalog.updated.last())
        }
    }

    test("delete names the captured schedule and session, and cancels when the entry disappears") {
        val entry = schedule(17, "Run report")
        val group = group(3, "Planning", entry)
        val catalog = RecordingSchedulesCatalog(group)
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            setContentAndSnapshot { CatalogScene(catalog) }
            suspend fun confirmDialog(): String {
                clickText(awaitText("Run report"), "Run report", MouseEvent.Button.Right)
                clickText(awaitText("Delete…"), "Delete…")
                return awaitText("Delete “Run report” from Planning?")
            }
            clickText(confirmDialog(), "[Cancel]")
            awaitText("Run report", absent = "Delete schedule")
            assertTrue(catalog.deleted.isEmpty())

            confirmDialog()
            catalog.replace()
            awaitText("No schedules", absent = "Delete schedule")
            assertTrue(catalog.deleted.isEmpty())

            catalog.replace(group)
            clickText(confirmDialog(), "[Delete]")
            awaitText("Run report", absent = "Delete schedule")
            assertEquals(listOf(17L), catalog.deleted)
        }
    }
}

@Composable
private fun CatalogScene(
    catalog: SchedulesCatalogViewModel,
    deleteEnabled: (AgentId) -> Boolean = { true },
    onCopyId: ((String, String) -> Unit)? = null,
) {
    WithMosaicComponentRenderers {
        TuiTheme(colorScheme = TuiTheme.colorScheme.copy(error = Color(171, 31, 47))) {
            TuiPopupHost(Modifier.width(90).height(28)) {
                val renderer = rememberMosaicSchedulesSidebar(
                    catalog, emptyList(), null, onFailure = { throw it }, onCopyId = onCopyId, deleteEnabled = deleteEnabled,
                )
                Box(Modifier.width(36).height(24)) { renderer.Content(36) }
                renderer.Overlays()
            }
        }
    }
}

private fun TestMosaic<String>.clickText(
    snapshot: String,
    text: String,
    button: MouseEvent.Button = MouseEvent.Button.Left,
    row: Int = snapshot.lines().indexOfFirst { text in it },
) {
    val col = snapshot.lines().getOrNull(row)?.indexOf(text) ?: -1
    assertTrue(col >= 0, snapshot)
    click(col + 1, row, button)
}

private fun TestMosaic<String>.click(x: Int, y: Int, button: MouseEvent.Button = MouseEvent.Button.Left) {
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Press, button))
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Release))
}

private suspend fun TestMosaic<String>.awaitText(
    present: String, absent: String? = null, ready: () -> Boolean = { true },
): String {
    var seen = ""
    repeat(8) {
        seen = withTimeoutOrNull(250) { awaitSnapshot() }
            ?: draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        if (present in seen && (absent == null || absent !in seen) && ready()) return seen
    }
    error("Expected '$present' without '$absent' in:\n$seen")
}

private fun schedule(
    id: Long,
    description: String,
    cron: String? = null,
) = ScheduleItem(id, description, cron, Instant.parse("2030-05-01T12:00:00Z") + id.minutes)

private fun group(id: Int, title: String, vararg items: ScheduleItem): ScheduleSessionGroup = ScheduleSessionGroup(
    AgentId(id), title, expanded = true, running = false, hasPendingAsk = false,
    completionStatus = null, environmentOnline = true, items = items.toList(),
)

private data class ScheduleUpdate(val id: Long, val trigger: ScheduleTriggerSpec?, val description: String?)

private class RecordingSchedulesCatalog(vararg initial: ScheduleSessionGroup) : SchedulesCatalogViewModel {
    override val state = MutableStateFlow(SchedulesCatalogState(loading = false))
    private var groups = initial.toList()
    val opened = mutableListOf<AgentId>()
    val renamed = mutableListOf<AgentId>()
    val completions = mutableListOf<Pair<AgentId, AgentCompletionOutcome?>>()
    val requestedDelete = mutableListOf<AgentId>()
    val deleted = mutableListOf<Long>()
    val updated = mutableListOf<ScheduleUpdate>()
    init { setShowArchived(false) }

    fun replace(vararg groups: ScheduleSessionGroup) {
        this.groups = groups.toList()
        setShowArchived(state.value.showArchived)
    }

    override fun refresh() = Unit
    override fun setShowArchived(enabled: Boolean) {
        val visible = groups.filter { enabled || !it.archived }
        state.value = state.value.copy(
            groups = if (visible.isEmpty()) emptyList()
                else listOf(ScheduleEnvironmentGroup("internal-workstation", listOf(ScheduleDirectoryGroup("/workspace", visible)))),
            showArchived = enabled,
        )
    }
    override fun toggleSession(rootAgentId: AgentId) {
        replace(*groups.map { if (it.rootAgentId == rootAgentId) it.copy(expanded = !it.expanded) else it }.toTypedArray())
    }
    override suspend fun open(rootAgentId: AgentId) { opened += rootAgentId }
    override suspend fun rename(rootAgentId: AgentId) { renamed += rootAgentId }
    override suspend fun setCompletion(rootAgentId: AgentId, outcome: AgentCompletionOutcome?) { completions += rootAgentId to outcome }
    override suspend fun requestDelete(rootAgentId: AgentId) { requestedDelete += rootAgentId }
    override fun clearActionError() { state.value = state.value.copy(actionError = null) }
    override fun submitScheduleMutation(rootAgentId: AgentId, scheduleId: Long, mutation: ScheduleMutation) =
        CompletableDeferred<String?>(value = null).also {
            when (mutation) {
                is ScheduleMutation.Edit -> updated += ScheduleUpdate(scheduleId, mutation.trigger, mutation.description)
                ScheduleMutation.Delete -> deleted += scheduleId
            }
        }
    override fun close() = Unit
}
