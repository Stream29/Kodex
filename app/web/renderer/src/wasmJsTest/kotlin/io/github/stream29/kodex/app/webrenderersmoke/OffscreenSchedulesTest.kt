package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentschedule.contract.*
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.ui.compose.ComposeSchedulesCatalog
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.ui.compose.rememberBrowserIdCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenSchedulesTest by testSuite {
    test("selected schedule chip keeps its stroke at the 32dp surface inside its 48dp slot") { offscreenTest {
        val entry = webSchedule(10, "Chip focus")
        val port = WebSchedulesPort(listOf(entry))
        val model = createSchedulesCatalogViewModel(CoroutineScope(currentCoroutineContext()), port, UnifiedCatalogFixture(emptyList()))
        val scene = OffscreenScene.create(width = 800, height = 650) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 48.dp) {
                ComposeSchedulesCatalog(model, 0.dp, { throw it })
            }
        }
        fun chip(label: String) = generateSequence(scene.text(label)) { it.parent }.first {
            it.config.contains(SemanticsProperties.Selected)
        }
        try {
            scene.settle { scene.hasText(entry.record.description) }
            scene.openScheduleEditor(entry.record.description)
            val label = "One-shot at"
            assertEquals(true, chip(label).config.getOrNull(SemanticsProperties.Selected))
            val bounds = scene.text(label).boundsInWindow
            val center = chip(label).boundsInWindow.center
            val rows = (center.y.toInt() - 24)..(center.y.toInt() - 10)
            val quiet = scene.pixels(center.x.toInt(), rows)
            scene.requestFocus(chip(label))
            scene.settle { scene.overlayTextFocused(label) }
            val focused = scene.pixels(center.x.toInt(), rows)
            val edge = focused.indices.filter { focused[it] != quiet[it] }
            assertTrue(edge.isNotEmpty(), "The selected chip must gain a visible stroke")
            assertTrue(edge.first() in 7..9, "The stroke must start at the chip, not the touch box: $edge")
            assertEquals(true, chip(label).config.getOrNull(SemanticsProperties.Selected))
            assertEquals(bounds, scene.text(label).boundsInWindow)
            assertTrue(port.updates.isEmpty())
        } finally { scene.close(); model.close() }
    } }

    test("Schedules uses the same four levels for one and many children, renders error and awaiting event independently, and omits archive and completion") { offscreenTest {
        val daily = webSchedule(1, "Daily build", cron = "0 9 * * *").copy(
            sessionRunning = true, sessionHasPendingAsk = true, sessionHasError = true,
        )
        val hourly = daily.copy(record = daily.record.copy(scheduleId = 2, description = "Hourly check", cron = "0 * * * *"))
        val single = webSchedule(3, "Friday review", cron = "0 18 * * Fri", acp = true, sessionId = 18)
        val waiting = webSchedule(4, "Retired reminder", sessionId = 9).copy(
            sessionName = "Waiting schedule owner",
            sessionAwaitingEvent = true,
            sessionHasError = true,
            createdAt = Instant.parse("2026-12-10T01:01:01Z"),
            updatedAt = Instant.parse("2026-12-11T02:02:02Z"),
        )
        val port = WebSchedulesPort(listOf(daily, hourly, single, waiting))
        val actions = UnifiedCatalogFixture(emptyList())
        val scope = CoroutineScope(currentCoroutineContext())
        val model = createSchedulesCatalogViewModel(scope, port, actions)
        val toastHost = FrontendToastHost(scope)
        val clipboard = mutableListOf<String>()
        var errorColor = androidx.compose.ui.graphics.Color.Unspecified
        val scene = OffscreenScene.create(width = 380, height = 720) {
            errorColor = MaterialTheme.colorScheme.error
            val copy = rememberBrowserIdCopy(toastHost) { clipboard += it; true }
            ComposeSchedulesCatalog(model, 0.dp, { throw it }, selected = single.rootAgentId, onCopyId = copy)
            FrontendToastOverlay(toastHost.toasts.collectAsState().value, toastHost::dismissToast, Modifier)
        }
        try {
            scene.settle {
                scene.hasText("Daily build") && scene.hasText("Hourly check") &&
                    scene.hasText("Friday review") && scene.hasText("Retired reminder")
            }
            assertFalse(scene.hasDescription("Schedules options"))
            assertFalse(scene.hasText("Show archived"))
            val environment = scene.text("Unknown").boundsInWindow
            val directory = scene.text("project").boundsInWindow
            val parent = scene.text("Build session").boundsInWindow
            val child = scene.text("Daily build").boundsInWindow
            val spinners = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
            }
            assertEquals(1, spinners.size)
            assertTrue(spinners.single().boundsInWindow.right <= parent.left, "The spinner precedes the parent title")
            assertTrue(spinners.single().boundsInWindow.center.y in parent.top..parent.bottom, "The spinner stays on the title line")
            assertTrue(environment.left < directory.left && directory.left < parent.left &&
                directory.left < child.left && parent.top < child.top, "$environment -> $directory -> $parent -> $child")
            assertTrue(scene.text("Awaiting reply").boundsInWindow.bottom <= child.top, "Pending reply belongs to the parent")
            assertTrue(scene.hasText("Error"), "Error badge must not be masked by Awaiting reply")
            assertTrue(scene.hasText("Daily 09:00") && scene.hasText("Hourly") && scene.hasText("Fri 18:00"), "Readable periods")
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text.startsWith("Next ") } })
            assertFalse(scene.hasText("ACP"))

            scene.click("Review session")
            scene.click("Daily build")
            scene.settle { actions.opened == listOf(single.rootAgentId, daily.rootAgentId) }
            scene.clickDescription("Collapse schedules for Build session")
            scene.settle { !scene.hasText("Daily build") && scene.hasText("Friday review") }
            scene.contextText("Review session")
            scene.settle { scene.hasText("Collapse") && scene.hasText("Rename") }
            assertFalse(scene.hasText("Archive") || scene.hasText("Unarchive"))
            scene.click("Collapse")
            scene.settle { !scene.hasText("Friday review") }
            scene.clickDescription("Expand schedules for Review session")
            scene.settle { scene.hasText("Friday review") }

            scene.contextText("Review session")
            scene.settle { scene.hasText("Rename") }
            port.setRunning(single.rootAgentId, true)
            scene.settle {
                scene.hasText("Rename") && model.state.value.groups.single().directories.single().sessions
                    .single { it.rootAgentId == single.rootAgentId }.running
            }
            assertTrue(generateSequence(scene.text("Delete")) { it.parent }.any {
                it.config.getOrNull(SemanticsProperties.Disabled) != null
            })
            scene.click("Delete")
            assertTrue(actions.deleted.isEmpty() && scene.hasText("Rename"))
            scene.click("Rename")
            scene.settle {
                actions.renamed == listOf(single.rootAgentId) && !scene.hasText("Rename") && scene.overlayTextFocused("Review session")
            }
            scene.contextText("Friday review")
            scene.settle { scene.hasText("Edit…") && scene.hasText("Delete…") }
            assertFalse(scene.hasText("Rename") || scene.hasText("Archive"))
            scene.escape()
            scene.settle { !scene.hasText("Edit…") }

            scene.click("project")
            scene.settle { !scene.hasText("Review session") }
            scene.click("Unknown")
            scene.settle { !scene.hasText("project") }
            scene.click("Unknown")
            scene.settle { scene.hasText("project") && !scene.hasText("Review session") }
            scene.click("project")
            scene.settle { scene.hasText("Friday review") && !scene.hasText("Daily build") && scene.hasText("Retired reminder") && scene.hasText("Awaiting event") }
            assertFalse(scene.hasText("Failed") || scene.hasText("Completed"))
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(assertNotNull(scene.text("Error").config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
            assertEquals(errorColor, layouts.single().layoutInput.style.color)
            scene.contextText("Waiting schedule owner")
            scene.settle { scene.hasText("Session #9") && scene.hasText("Copy session ID") }
            assertTrue(scene.hasText("Status: Scheduled, Awaiting event, Error") && scene.hasText("Environment: Unknown"))
            assertFalse(scene.hasText("Index: 9") || scene.hasText("Archive") || scene.hasText("Unarchive") ||
                scene.hasText("Complete as successful") || scene.hasText("Complete as failed") || scene.hasText("Reopen") || scene.hasText("Stop"))
            assertFalse(scene.hasText("mac") || scene.hasText("Environment: mac"))
            val menuTexts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue(menuTexts.none { '\u00B7' in it }, "Schedules menu must not render U+00B7: $menuTexts")
            for (label in listOf("Created at: ", "Updated at: ")) {
                assertTrue(scene.nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(label) }
                })
            }
            scene.click("Copy session ID")
            scene.settle { clipboard == listOf("9") && scene.hasText("Session ID copied") && scene.overlayTextFocused("Waiting schedule owner") }
        } finally { scene.close(); model.close() }
    } }

    test("schedule editor validates and saves one-shot, cron, and delay modes") { offscreenTest {
        val entry = webSchedule(5, "Review changes")
        val port = WebSchedulesPort(listOf(entry))
        val model = createSchedulesCatalogViewModel(CoroutineScope(currentCoroutineContext()), port, UnifiedCatalogFixture(emptyList()))
        val scene = OffscreenScene.create(width = 800, height = 650) {
            ComposeSchedulesCatalog(model, 0.dp, { throw it })
        }
        try {
            scene.settle { scene.hasText(entry.record.description) }
            scene.openScheduleEditor(entry.record.description)
            assertTrue(scene.hasScheduleFieldValue(entry.record.triggerAt.toString()))
            assertTrue(scene.hasScheduleFieldValue(entry.record.description))
            scene.click("Save")
            assertTrue(port.updates.isEmpty(), "An unchanged draft must not send an update")

            scene.click("Cron")
            scene.settle { scene.hasDescription("Cron expression") }
            scene.editScheduleField("Cron expression", "75 * * * *")
            scene.settle { scene.hasText("Value 75 out of range 0..59 in cron minute field.") }
            scene.click("Save")
            assertTrue(port.updates.isEmpty(), "An invalid cron must not send an update")
            scene.editScheduleField("Description", "Review build")
            scene.editScheduleField("Cron expression", "*/5 * * * *")
            scene.settle(waitForIdle = false) { scene.hasScheduleFieldValue("*/5 * * * *") }
            scene.saveSchedule()
            scene.settle { !scene.hasText("Edit schedule") && scene.hasText("Cron: */5 * * * *") }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.Cron("*/5 * * * *"), "Review build"), port.updates.single())

            scene.openScheduleEditor("Review build")
            assertTrue(scene.hasScheduleFieldValue("*/5 * * * *"))
            scene.click("One-shot at")
            scene.settle { scene.hasDescription("Trigger instant") }
            val next = Instant.parse("2030-01-01T09:00:00Z")
            scene.editScheduleField("Trigger instant", next.toString())
            scene.settle(waitForIdle = false) { scene.hasScheduleFieldValue(next.toString()) }
            scene.saveSchedule()
            scene.settle { !scene.hasText("Edit schedule") && scene.hasText("Once") }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.At(next), null), port.updates.last())

            scene.openScheduleEditor("Review build")
            scene.click("Delay seconds")
            scene.settle { scene.hasText("Enter a positive whole number of seconds.") }
            scene.editScheduleField("Delay in seconds", "60")
            scene.settle(waitForIdle = false) { scene.hasScheduleFieldValue("60") }
            scene.saveSchedule()
            scene.settle { !scene.hasText("Edit schedule") && port.updates.size == 3 }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.DelaySeconds(60), null), port.updates.last())
        } finally { scene.close(); model.close() }
    } }

    test("delete confirmation removes only the selected child and preserves its sibling and parent") { offscreenTest {
        val first = webSchedule(6, "Review output")
        val sibling = webSchedule(7, "Review logs")
        val port = WebSchedulesPort(listOf(first, sibling))
        val model = createSchedulesCatalogViewModel(CoroutineScope(currentCoroutineContext()), port, UnifiedCatalogFixture(emptyList()))
        val scene = OffscreenScene.create { ComposeSchedulesCatalog(model, 0.dp, { throw it }) }
        suspend fun openConfirmation() {
            scene.contextText("Review output")
            scene.settle { scene.hasText("Delete…") }
            scene.click("Delete…")
            scene.settle { scene.hasText("Delete “Review output” from Build session?") }
        }
        try {
            scene.settle { scene.hasText("Review output") }
            openConfirmation()
            assertTrue(port.deletions.isEmpty())
            scene.click("Cancel")
            scene.settle { !scene.hasText("Delete schedule") && scene.hasText("Review output") }
            assertTrue(port.deletions.isEmpty())
            openConfirmation()
            val response = CompletableDeferred<Unit>()
            port.deleteResponse = response
            scene.click("Delete")
            scene.settle(waitForIdle = false) { scene.hasText("Deleting…") && !scene.hasText("Review output") }
            assertTrue(scene.hasText("Delete schedule"), "A list refresh is not the command receipt")
            response.completeExceptionally(IllegalStateException("Delete failed", IllegalArgumentException("Schedule lock held")))
            scene.settle { scene.hasText("Could not delete schedule #6: Delete failed; caused by Schedule lock held") }
            assertTrue(scene.hasText("Delete schedule"))
            scene.click("Cancel")
            scene.settle { scene.hasText("Dismiss error") }
            scene.click("Dismiss error")
            scene.settle { !scene.hasText("Dismiss error") }
            port.replace(listOf(first, sibling))
            port.deleteResponse = null
            scene.settle { scene.hasText("Review output") }
            openConfirmation()
            scene.click("Delete")
            scene.settle { !scene.hasText("Review output") && !scene.hasText("Delete schedule") }
            assertEquals(listOf(6L, 6L), port.deletions)
            assertTrue(scene.hasText("Review logs") && scene.hasText("Build session"))
            port.removeAll()
            scene.settle { scene.hasText("No schedules") && !scene.hasText("Build session") }
        } finally { scene.close(); model.close() }
    } }
}

private suspend fun OffscreenScene.openScheduleEditor(description: String) {
    contextText(description)
    settle { hasText("Edit…") }
    click("Edit…")
    settle { hasText("Edit schedule") && hasDescription("Description") }
}

private fun OffscreenScene.hasScheduleFieldValue(value: String): Boolean =
    nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == value }

private fun OffscreenScene.editScheduleField(label: String, value: String) {
    fun action(node: SemanticsNode): ((AnnotatedString) -> Boolean)? =
        node.config.getOrNull(SemanticsActions.SetText)?.action ?: node.children.firstNotNullOfOrNull(::action)
    assertTrue(assertNotNull(action(descriptionNode(label)))(AnnotatedString(value)))
}

private fun OffscreenScene.saveSchedule() {
    val button = generateSequence(text("Save")) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick) != null }
    assertTrue(assertNotNull(button.config.getOrNull(SemanticsActions.OnClick)?.action)())
}

private fun webSchedule(id: Long, description: String, cron: String? = null, acp: Boolean = false, sessionId: Int = 8) =
    ManagedScheduleEntry(
        ScheduleRecord(id, AgentId(sessionId),
            Instant.parse("2030-01-01T09:00:00Z"), cron, description, Instant.fromEpochSeconds(0)),
        sessionName = if (acp) "Review session" else "Build session",
        cwd = "/work/project", environmentId = "mac", environmentOnline = true,
    )

private data class WebScheduleUpdate(val id: Long, val trigger: ScheduleTriggerSpec?, val description: String?)

private class WebSchedulesPort(initial: List<ManagedScheduleEntry>) : SchedulesCatalogPort {
    private val entries = MutableStateFlow(initial)
    val updates = mutableListOf<WebScheduleUpdate>()
    val deletions = mutableListOf<Long>()
    var deleteResponse: CompletableDeferred<Unit>? = null
    fun replace(value: List<ManagedScheduleEntry>) { entries.value = value }
    fun setRunning(root: AgentId, running: Boolean) {
        entries.value = entries.value.map { if (it.rootAgentId == root) it.copy(sessionRunning = running) else it }
    }
    fun removeAll() { entries.value = emptyList() }
    override suspend fun listAllSchedules() = entries.value
    override fun getSchedulesFlow(onLoadError: (Throwable) -> Unit) = entries
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
        updates += WebScheduleUpdate(scheduleId, trigger, description)
        entries.value = entries.value.map { entry ->
            val current = entry.record
            if (current.scheduleId != scheduleId) return@map entry
            val edited = when (trigger) {
                is ScheduleTriggerSpec.At -> current.copy(triggerAt = trigger.triggerAt, cron = null)
                is ScheduleTriggerSpec.DelaySeconds -> current.copy(triggerAt = Instant.fromEpochSeconds(trigger.seconds), cron = null)
                is ScheduleTriggerSpec.Cron -> current.copy(cron = trigger.expression)
                null -> current
            }
            entry.copy(record = edited.copy(description = description ?: edited.description))
        }
    }
    override suspend fun deleteSchedule(scheduleId: Long) {
        deletions += scheduleId
        entries.value = entries.value.filterNot { it.record.scheduleId == scheduleId }
        deleteResponse?.await()
    }
}
