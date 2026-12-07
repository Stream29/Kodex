package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.schedules.ScheduleCatalogFocus
import io.github.stream29.kodex.app.schedules.ScheduleSessionKey
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.ComposeSchedulesCatalog
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenSchedulesTest by testSuite {
    test("Schedules rail opens the sorted session groups and filters using the selected child's root") { offscreenTest {
        val child = loadingScheduleTab(73, "Build worker")
        val other = loadingScheduleTab(84, "Other tab")
        val root = AgentId(70)
        val build = webSchedule(3, root.value, 30, "Start build", session = "Build session")
        val followup = webSchedule(4, root.value, 50, "Check build", session = "Build session", cron = "*/5 * * * *")
        val earliest = webSchedule(1, 8, 10, "Check workspace", session = "Workspace")
        val fallback = webSchedule(2, 84, 20, "Inspect output")
        val port = WebSchedulesPort(listOf(followup, build, fallback, earliest))
        val openedSessions = mutableListOf<AgentId>()
        val openedAgents = mutableListOf<AgentId>()
        val model = createSchedulesCatalogViewModel(
            CoroutineScope(currentCoroutineContext()), port, { openedSessions += it }, { openedAgents += it }, {},
        )
        val app = object : NavigationApplication(listOf(child, other)) {
            override val schedulesCatalog = model
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override suspend fun selectTab(target: AgentTabViewModel): Boolean =
                super.selectTab(target).also {
                    model.setFocus(builtInScheduleFocus(assertNotNull(navigation.value.selectedRootAgentId), target.agentId))
                }
        }
        app.navigation.value = app.navigation.value.copy(
            selection = ApplicationTabSelection.SelectedTab(0),
            parentAgentIds = mapOf(child.agentId to AgentId(72), AgentId(72) to root),
        )
        // The application owns filtering focus independently of whether its sidebar is mounted.
        model.setFocus(builtInScheduleFocus(root, child.agentId))
        val failures = mutableListOf<Throwable>()
        val prefs = TestSidebarPreferences(SidebarSettings(leftWidth = 38, rightWidth = 24))
        val newLineKey = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create(width = 1300, height = 730) {
            ComposeApplicationScreen(app, newLineKey, prefs, failures::add, { false })
        }
        try {
            scene.settle { scene.hasDescription("Schedules") && scene.hasText("Loading Agent…") }
            assertFalse(scene.hasText("Schedules"))
            val rail = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Schedules") == true
            }.boundsInWindow
            assertTrue(rail.right <= 40f, "Schedules belongs to the left rail")
            scene.clickDescription("Schedules")
            scene.settle {
                prefs.state.value.activeLeft == ToolWindowId.Schedules &&
                    scene.hasText("Schedules") && scene.hasText("Workspace") && scene.hasText("Session #84") &&
                    scene.hasText(build.record.description) && scene.hasText(followup.record.description)
            }
            assertTrue(scene.text("Workspace").boundsInWindow.top < scene.text("Session #84").boundsInWindow.top)
            assertTrue(scene.text(build.record.description).boundsInWindow.top < scene.text(followup.record.description).boundsInWindow.top)
            assertTrue(scene.hasText("2 schedules"))
            assertTrue(scene.hasText("Next: ${scheduleTriggerTimeLabel(build.record.triggerAt)}"))
            assertTrue(scene.hasText("One-shot"))
            assertTrue(scene.hasText("Cron: */5 * * * *"))
            assertFalse(scene.hasText("Agent #73"))
            assertTrue(scene.scheduleLabelSelected("Build session"))
            assertFalse(scene.scheduleLabelSelected(followup.record.description))
            assertFalse(scene.scheduleLabelSelected(build.record.description))

            // The third group is open by default because it owns the selected child; it can still be folded.
            scene.click("Build session")
            scene.settle { !scene.hasText(build.record.description) }
            scene.click("Build session")
            scene.settle { scene.hasText(build.record.description) }
            scene.click(build.record.description)
            scene.contextText(followup.record.description)
            scene.settle { scene.hasText("Open agent") }
            scene.click("Open agent")
            scene.settle { openedSessions == listOf(root, root) && openedAgents.isEmpty() && !scene.hasText("Open agent") }

            scene.chooseSchedulesOption("Refresh")
            scene.settle { port.refreshes == 1 && !scene.hasText("Refresh") }
            scene.chooseSchedulesOption("Current session only")
            scene.settle { model.state.value.filterCurrentSessionOnly && !scene.hasText("Workspace") && scene.hasText("Build session") }

            app.selectTab(other)
            scene.settle { scene.hasText("Session #84") && scene.hasText(fallback.record.description) && !scene.hasText("Build session") }
            assertTrue(scene.scheduleLabelSelected(fallback.record.description))
            scene.chooseSchedulesOption("Current session only")
            scene.settle { !model.state.value.filterCurrentSessionOnly && scene.hasText("Workspace") }

            scene.clickDescription("Schedules")
            scene.settle { prefs.state.value.activeLeft == null && !scene.hasDescription("Left sidebar") }
            assertTrue(failures.isEmpty())
        } finally {
            scene.close()
            model.close()
        }
    } }

    test("ACP groups have independent expansion, selection, filtering and open actions") { offscreenTest {
        val root = AgentId(8)
        val acpId = AcpSessionId(root.value)
        val builtIn = webSchedule(1, root.value, 10, "Built-in reminder")
        val acp = ManagedScheduleEntry(
            record = builtIn.record.copy(
                scheduleId = 2, target = ScheduleTarget.AcpSession(acpId), description = "ACP reminder",
            ),
        )
        val namedAcp = acp.copy(
            record = acp.record.copy(scheduleId = 3, target = ScheduleTarget.AcpSession(AcpSessionId(9))),
            sessionRef = SessionRef.Acp(AcpSessionId(9)),
            sessionName = "Review",
        )
        val opened = mutableListOf<AcpSessionId>()
        val model = createSchedulesCatalogViewModel(
            CoroutineScope(currentCoroutineContext()), WebSchedulesPort(listOf(acp, namedAcp, builtIn)),
            { error("Unexpected built-in session open") }, { error("Unexpected agent open") }, { opened += it },
        )
        model.setFocus(ScheduleCatalogFocus(ScheduleSessionKey.Acp(acpId), acp.record.target))
        val scene = OffscreenScene.create(width = 800, height = 650) { ComposeSchedulesCatalog(model, endInset = 0.dp) }
        try {
            scene.settle { scene.hasText("ACP reminder") && scene.hasText("Built-in reminder") && scene.hasText("ACP: Review") }
            assertTrue(scene.scheduleLabelSelected("ACP session #8"))
            assertTrue(scene.scheduleLabelSelected("ACP reminder"))
            assertFalse(scene.scheduleLabelSelected("Session #8"))
            assertFalse(scene.scheduleLabelSelected("Built-in reminder"))

            scene.click("Session #8")
            scene.settle { !scene.hasText("Built-in reminder") && scene.hasText("ACP reminder") }
            scene.click("ACP reminder")
            scene.contextText("ACP reminder")
            scene.settle { scene.hasText("Open ACP session") }
            scene.click("Open ACP session")
            scene.settle { opened == listOf(acpId, acpId) && !scene.hasText("Open ACP session") }

            scene.chooseSchedulesOption("Current session only")
            scene.settle { scene.hasText("ACP reminder") && !scene.hasText("Session #8") && !scene.hasText("ACP: Review") }
            model.setFocus(ScheduleCatalogFocus(ScheduleSessionKey.Acp(AcpSessionId(10)), ScheduleTarget.AcpSession(AcpSessionId(10))))
            scene.settle { scene.hasText("No schedules for the current session") }
            model.setFocus(null)
            scene.settle { scene.hasText("Select a session to see its schedules.") }
        } finally {
            scene.close()
            model.close()
        }
    } }

    test("schedule editor validates and saves one-shot, cron, and delay modes") { offscreenTest {
        val entry = webSchedule(5, 8, 90, "Review changes", session = "Workspace")
        val port = WebSchedulesPort(listOf(entry))
        val model = createSchedulesCatalogViewModel(CoroutineScope(currentCoroutineContext()), port, {}, {}, {})
        val scene = OffscreenScene.create(width = 800, height = 650) {
            ComposeSchedulesCatalog(model, endInset = 0.dp)
        }
        try {
            scene.settle { scene.hasText(entry.record.description) }
            scene.openScheduleEditor(entry.record.description)
            assertTrue(scene.hasScheduleFieldValue(entry.record.triggerAt.toString()))
            assertTrue(scene.hasScheduleFieldValue(entry.record.description))
            scene.click("Save")
            assertTrue(port.updates.isEmpty(), "An unchanged draft must not send an update")

            scene.click("Cron")
            scene.settle("Cron editor is mounted") { scene.hasDescription("Cron expression") }
            assertTrue(scene.hasText("A five-field cron expression, evaluated in the backend time zone."))
            scene.editScheduleField("Cron expression", "75 * * * *")
            scene.settle("invalid cron is rendered in the field", waitForIdle = false) {
                scene.hasScheduleFieldValue("75 * * * *")
            }
            scene.settle("invalid cron shows its validation error") {
                scene.hasText("Value 75 out of range 0..59 in cron minute field.")
            }
            scene.click("Save")
            assertTrue(port.updates.isEmpty(), "An invalid cron must not send an update")
            scene.editScheduleField("Description", "Review build")
            scene.settle("description edit arrives", waitForIdle = false) { scene.hasScheduleFieldValue("Review build") }
            scene.editScheduleField("Cron expression", "*/5 * * * *")
            scene.settle("valid cron edit arrives", waitForIdle = false) { scene.hasScheduleFieldValue("*/5 * * * *") }
            scene.saveSchedule()
            scene.settle("cron save updates the catalog", waitForIdle = false) {
                !scene.hasText("Edit schedule") && scene.hasText("Cron: */5 * * * *")
            }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.Cron("*/5 * * * *"), "Review build"), port.updates.single())

            scene.openScheduleEditor("Review build", contextClick = true)
            assertTrue(scene.hasScheduleFieldValue("*/5 * * * *"))
            scene.click("One-shot at")
            scene.settle("one-shot editor is mounted") { scene.hasDescription("Trigger instant") }
            val newAt = Instant.parse("2030-01-01T09:00:00Z")
            scene.editScheduleField("Trigger instant", newAt.toString())
            scene.settle("one-shot edit arrives", waitForIdle = false) { scene.hasScheduleFieldValue(newAt.toString()) }
            scene.saveSchedule()
            scene.settle("one-shot save updates the catalog", waitForIdle = false) {
                !scene.hasText("Edit schedule") && scene.hasText("One-shot")
            }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.At(newAt), null), port.updates.last())

            scene.openScheduleEditor("Review build")
            scene.click("Delay seconds")
            scene.settle("delay editor is mounted with validation") {
                scene.hasDescription("Delay in seconds") && scene.hasText("Enter a positive whole number of seconds.")
            }
            scene.editScheduleField("Delay in seconds", "60")
            scene.settle("delay edit arrives", waitForIdle = false) { scene.hasScheduleFieldValue("60") }
            scene.saveSchedule()
            scene.settle("delay save arrives", waitForIdle = false) { !scene.hasText("Edit schedule") && port.updates.size == 3 }
            assertEquals(WebScheduleUpdate(5, ScheduleTriggerSpec.DelaySeconds(60), null), port.updates.last())
        } finally {
            scene.close()
            model.close()
        }
    } }

    test("deleting a schedule names its target session and only sends the confirmed command") { offscreenTest {
        val entry = webSchedule(6, 8, 90, "Review output", session = "Workspace")
        val port = WebSchedulesPort(listOf(entry))
        val model = createSchedulesCatalogViewModel(CoroutineScope(currentCoroutineContext()), port, {}, {}, {})
        val scene = OffscreenScene.create {
            ComposeSchedulesCatalog(model, endInset = 0.dp)
        }
        suspend fun openConfirmation() {
            scene.clickDescription("Options for Review output")
            scene.settle { scene.hasText("Delete…") }
            scene.click("Delete…")
            scene.settle { scene.hasText("Delete “Review output” from Workspace?") }
        }
        try {
            scene.settle { scene.hasText("Review output") }
            openConfirmation()
            assertTrue(port.deletions.isEmpty())
            scene.click("Cancel")
            scene.settle { !scene.hasText("Delete schedule") && scene.hasText("Review output") }
            assertTrue(port.deletions.isEmpty())
            openConfirmation()
            scene.click("Delete")
            scene.settle { scene.hasText("No schedules") && !scene.hasText("Delete schedule") }
            assertEquals(listOf(6L), port.deletions)
            assertFalse(scene.hasText("Review output"))
        } finally {
            scene.close()
            model.close()
        }
    } }
}

private fun loadingScheduleTab(id: Int, label: String) = NavigationAgentTab(id, label, NavigationAgent()).apply {
    agent.value = null
    lifecycle.value = PersistedSessionLifecycleState.Loading
}

private fun builtInScheduleFocus(root: AgentId, agent: AgentId): ScheduleCatalogFocus =
    ScheduleCatalogFocus(ScheduleSessionKey.BuiltIn(root), ScheduleTarget.BuiltInAgent(agent))

private suspend fun OffscreenScene.chooseSchedulesOption(label: String) {
    clickDescription("Schedules options")
    settle { hasText(label) }
    click(label)
}

private suspend fun OffscreenScene.openScheduleEditor(description: String, contextClick: Boolean = false) {
    if (contextClick) contextText(description) else clickDescription("Options for $description")
    settle { hasText("Edit…") }
    click("Edit…")
    settle { hasText("Edit schedule") && hasDescription("Description") }
}

private fun OffscreenScene.scheduleLabelSelected(label: String): Boolean {
    fun SemanticsNode.containsLabel(): Boolean =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            children.any { it.containsLabel() }
    return nodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true && it.containsLabel() }
}

private fun OffscreenScene.hasScheduleFieldValue(value: String): Boolean =
    nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == value }

private fun OffscreenScene.editScheduleField(label: String, value: String) {
    val field = nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
    fun action(node: SemanticsNode): ((AnnotatedString) -> Boolean)? =
        node.config.getOrNull(SemanticsActions.SetText)?.action ?: node.children.firstNotNullOfOrNull(::action)
    assertTrue(assertNotNull(action(field))(AnnotatedString(value)))
}

private fun OffscreenScene.saveSchedule() {
    val save = text("Save")
    val button = generateSequence(save) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick) != null }
    assertTrue(assertNotNull(button.config.getOrNull(SemanticsActions.OnClick)?.action)())
}

private fun webSchedule(
    id: Long,
    root: Int,
    seconds: Long,
    description: String,
    session: String? = null,
    cron: String? = null,
) = ManagedScheduleEntry(
    ScheduleRecord(id, AgentId(root), Instant.fromEpochSeconds(seconds), cron, description, Instant.fromEpochSeconds(0)),
    sessionName = session,
)

private data class WebScheduleUpdate(val id: Long, val trigger: ScheduleTriggerSpec?, val description: String?)

private class WebSchedulesPort(initial: List<ManagedScheduleEntry>) : SchedulesCatalogPort {
    private val entries = MutableStateFlow(initial)
    val updates = mutableListOf<WebScheduleUpdate>()
    val deletions = mutableListOf<Long>()
    var refreshes = 0
        private set

    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
        refreshes++
        return entries.value
    }

    override fun getSchedulesFlow() = entries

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
    }
}
