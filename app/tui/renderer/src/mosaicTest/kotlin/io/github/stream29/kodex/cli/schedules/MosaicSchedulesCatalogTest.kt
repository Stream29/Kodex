package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.PasteEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleCatalogFocus
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.ScheduleSessionKey
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val mosaicSchedulesCatalogTest by testSuite {
    test("renders ordered groups and entries, collapses, filters, and opens the exact target") {
        val first = schedule(10, 1, "Earlier trigger", rootName = "Release")
        val second = schedule(11, 1, "Later trigger", rootName = "Release", agent = 15, cron = "0 9 * * *")
        val other = schedule(12, 2, "Other trigger")
        val catalog = RecordingSchedulesCatalog(group(first, second), group(other))
        catalog.setFocus(ScheduleCatalogFocus(ScheduleSessionKey.BuiltIn(AgentId(1)), second.record.target))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            for (label in listOf("Schedules", "(2) Release", "Session #2", "One-shot", "Cron: 0 9 * * *", "Agent #15")) {
                assertTrue(label in screen, screen)
            }
            val lines = screen.lines()
            val titleRow = lines.indexOfFirst { "Earlier trigger" in it }
            assertTrue(titleRow >= 0 && titleRow < lines.indexOfFirst { "Later trigger" in it }, screen)
            assertTrue(lines.count { scheduleTriggerTimeLabel(first.record.triggerAt) in it } >= 2, screen)

            clickText(screen, "(2) Release")
            val collapsed = awaitText("▸ (2) Release")
            assertFalse("Earlier trigger" in collapsed || "Later trigger" in collapsed, collapsed)
            clickText(collapsed, "(2) Release")
            clickText(awaitText("Later trigger"), "Later trigger")
            awaitSnapshot()
            assertEquals(listOf(second), catalog.opened)

            clickText(awaitText("Other trigger"), "[…]")
            clickText(awaitText("Current session only"), "[ ] Current session only")
            val filtered = awaitText("Later trigger", absent = "Other trigger")
            assertTrue(catalog.state.value.filterCurrentSessionOnly)
            assertFalse("Session #2" in filtered, filtered)

            clickText(filtered, "[…]")
            clickText(awaitText("Refresh"), "Refresh")
            awaitText("Later trigger", absent = "Refresh")
            assertEquals(1, catalog.refreshes)
        }
    }

    test("ACP schedules keep their own group and expose an ACP open action") {
        val builtIn = schedule(10, 8, "Built-in reminder")
        val acpId = AcpSessionId(8)
        val acp = ManagedScheduleEntry(
            record = builtIn.record.copy(
                scheduleId = 11, target = ScheduleTarget.AcpSession(acpId), description = "ACP reminder",
            ),
        )
        val acpKey = ScheduleSessionKey.Acp(acpId)
        val catalog = RecordingSchedulesCatalog(
            group(builtIn), ScheduleSessionGroup(acpKey, null, null, "", listOf(acp)),
        )
        catalog.setFocus(ScheduleCatalogFocus(acpKey, acp.record.target))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            assertTrue("(1) Session #8" in screen && "(1) ACP session #8" in screen, screen)
            assertTrue("Built-in reminder" in screen && "ACP reminder" in screen, screen)
            assertFalse("Agent #" in screen, screen)
            clickText(screen, "(1) Session #8")
            val collapsed = awaitText("ACP reminder", absent = "Built-in reminder")
            clickText(collapsed, "ACP reminder")
            clickText(awaitText("ACP reminder"), "ACP reminder", MouseEvent.Button.Right)
            clickText(awaitText("Open ACP session"), "Open ACP session")
            awaitText("ACP reminder", absent = "Open ACP session")
            assertEquals(listOf(acp, acp), catalog.opened)

            clickText(awaitText("ACP reminder"), "[…]")
            clickText(awaitText("Current session only"), "[ ] Current session only")
            awaitText("ACP reminder", absent = "(1) Session #8")
            catalog.setFocus(null)
            awaitText("No current session", absent = "ACP reminder")
        }
    }

    test("row menu opens a root-level editor, validates modes, and sends only changed fields") {
        val entry = schedule(16, 3, "Send reminder", rootName = "Planning")
        val catalog = RecordingSchedulesCatalog(group(entry))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            val screen = setContentAndSnapshot { CatalogScene(catalog) }
            clickText(screen, "Send reminder", MouseEvent.Button.Right)
            clickText(awaitText("Open agent"), "Open agent")
            val closedMenu = awaitText("Send reminder", absent = "Open agent")
            assertEquals(listOf(entry), catalog.opened)

            val row = closedMenu.lines().indexOfFirst { "Send reminder" in it }
            clickText(closedMenu, "[…]", row = row)
            clickText(awaitText("Open agent"), "Edit")
            val editor = awaitText("Edit schedule")
            assertTrue("ISO-8601 instant" in editor && entry.record.triggerAt.toString() in editor, editor)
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
            val cronLabelRow = lines.indexOfLast { it.trim() == "Cron expression" }
            assertTrue(cronLabelRow >= 0 && lines[cronLabelRow + 1].isBlank(), invalidCron)
            click(lines[cronLabelRow].indexOf("Cron expression") + 1, cronLabelRow + 1)
            awaitText("Cron expression")
            sendPasteEvent(PasteEvent("0 9 * * *"))
            clickText(awaitText("0 9 * * *"), "[Save]")
            awaitText("Send reminder", absent = "Edit schedule")
            assertEquals(listOf(ScheduleUpdate(16, ScheduleTriggerSpec.Cron("0 9 * * *"), null)), catalog.updated)

            catalog.replace(group(entry.copy(record = entry.record.copy(cron = "0 9 * * *"))))
            clickText(awaitText("Cron: 0 9 * * *"), "Send reminder", MouseEvent.Button.Right)
            clickText(awaitText("Open agent"), "Edit")
            clickText(awaitText("backend time zone"), "[Cron]")
            clickText(awaitText("One-shot at"), "One-shot at")
            clickText(awaitText("ISO-8601 instant"), "[Save]")
            awaitText("Send reminder", absent = "Edit schedule")
            assertEquals(ScheduleUpdate(16, ScheduleTriggerSpec.At(entry.record.triggerAt), null), catalog.updated.last())
        }
    }

    test("delete names the captured schedule and session, and cancels when the entry disappears") {
        val entry = schedule(17, 3, "Run report", rootName = "Planning")
        val catalog = RecordingSchedulesCatalog(group(entry))
        runMosaicTest {
            state.size.value = Terminal.Size(90, 28)
            setContentAndSnapshot { CatalogScene(catalog) }
            suspend fun confirmDialog(): String {
                clickText(awaitText("Run report"), "Run report", MouseEvent.Button.Right)
                clickText(awaitText("Open agent"), "Delete")
                return awaitText("Delete “Run report” from Planning?")
            }
            clickText(confirmDialog(), "[Cancel]")
            awaitText("Run report", absent = "Delete schedule")
            assertTrue(catalog.deleted.isEmpty())

            confirmDialog()
            catalog.replace()
            awaitText("No schedules", absent = "Delete schedule")
            assertTrue(catalog.deleted.isEmpty())

            catalog.replace(group(entry))
            clickText(confirmDialog(), "[Delete]")
            awaitText("Run report", absent = "Delete schedule")
            assertEquals(listOf(17L), catalog.deleted)
        }
    }
}

@Composable
private fun CatalogScene(catalog: SchedulesCatalogViewModel) {
    WithMosaicComponentRenderers {
        TuiPopupHost(Modifier.width(90).height(28)) {
            val renderer = rememberMosaicSchedulesCatalog(catalog)
            Box(Modifier.width(26).height(24)) { renderer.Content(26) }
            renderer.Overlays()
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

private suspend fun TestMosaic<String>.awaitText(present: String, absent: String? = null): String {
    var seen = ""
    repeat(8) {
        seen = withTimeoutOrNull(250) { awaitSnapshot() }
            ?: draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        if (present in seen && (absent == null || absent !in seen)) return seen
    }
    error("Expected '$present' without '$absent' in:\n$seen")
}

private fun schedule(
    id: Long,
    root: Int,
    description: String,
    rootName: String? = null,
    agent: Int = root,
    cron: String? = null,
) = ManagedScheduleEntry(
    ScheduleRecord(
        id, AgentId(agent), Instant.parse("2030-05-01T12:00:00Z") + id.minutes, cron,
        description, Instant.parse("2030-01-01T10:00:00Z"),
    ), AgentId(root), rootName, isSubagent = root != agent,
)

private fun group(vararg items: ManagedScheduleEntry): ScheduleSessionGroup =
    ScheduleSessionGroup(
        ScheduleSessionKey.BuiltIn(requireNotNull(items[0].rootAgentId)),
        items[0].sessionName, null, "", items.toList(),
    )

private data class ScheduleUpdate(val id: Long, val trigger: ScheduleTriggerSpec?, val description: String?)

private class RecordingSchedulesCatalog(vararg initial: ScheduleSessionGroup) : SchedulesCatalogViewModel {
    override val state = MutableStateFlow(SchedulesCatalogState(initial.toList(), loading = false))
    private var groups = initial.toList()
    val opened = mutableListOf<ManagedScheduleEntry>()
    val deleted = mutableListOf<Long>()
    val updated = mutableListOf<ScheduleUpdate>()
    var refreshes = 0

    fun replace(vararg groups: ScheduleSessionGroup) {
        this.groups = groups.toList()
        setFilterCurrentSessionOnly(state.value.filterCurrentSessionOnly)
    }

    override fun refresh() { refreshes++ }
    override fun setFilterCurrentSessionOnly(enabled: Boolean) {
        state.value = state.value.copy(
            groups = if (enabled) groups.filter { it.key == state.value.focus?.session } else groups,
            filterCurrentSessionOnly = enabled,
        )
    }
    override fun setFocus(focus: ScheduleCatalogFocus?) {
        state.value = state.value.copy(
            focus = focus,
            groups = if (state.value.filterCurrentSessionOnly) groups.filter { it.key == focus?.session } else groups,
        )
    }
    override fun openTarget(entry: ManagedScheduleEntry) { opened += entry }
    override fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
        updated += ScheduleUpdate(scheduleId, trigger, description)
    }
    override fun deleteSchedule(scheduleId: Long) { deleted += scheduleId }
    override fun close() = Unit
}
