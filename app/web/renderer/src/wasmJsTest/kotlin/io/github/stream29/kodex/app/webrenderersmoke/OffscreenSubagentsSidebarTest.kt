package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionGroup
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.ui.WithUiEditorSurface
import io.github.stream29.kodex.app.ui.isUiEditorObscured
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.ui.compose.CompactTextButton
import io.github.stream29.kodex.app.ui.compose.rememberBrowserIdCopy
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.cli.app.AgentParentNavigation
import io.github.stream29.kodex.cli.app.SubagentsSidebarContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
val offscreenSubagentsSidebarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("renders sidebar states and activates pointer and keyboard actions") { offscreenTest {
        val root = AgentId(1)
        val child = AgentId(2)
        val rawEnvironment = "opaque-subagent-environment"
        val row = catalogFixtureRow(child, "Work #2", rawEnvironment, isChild = true).copy(cwd = "/repo")
        val failed = catalogFixtureRow(
            AgentId(3),
            "Previous work",
            rawEnvironment,
            isChild = true,
            completion = AgentStateValue.Completed.Failure(null, false),
            hasError = true,
        )
        val initial = SubagentsSidebarState.Ready(root, null, listOf(TaskSessionGroup(TaskSessionStatus.Idle, listOf(row, failed))),
            hiddenIdleCount = 30)
        val clipboard = mutableListOf<String>()
        val toastHost = FrontendToastHost(CoroutineScope(currentCoroutineContext()))
        val completions = mutableListOf<Pair<AgentId, AgentCompletionOutcome?>>()
        val childAgent = NavigationAgent()
        val rootTab = NavigationAgentTab(root.value, "Main", NavigationAgent())
        val childTab = NavigationAgentTab(child.value, "Work #2", childAgent, AgentTabRole.Subagent(root, root))
        val sidebarState = MutableStateFlow<SubagentsSidebarState>(
            SubagentsSidebarState.Failed("Could not load subagents: catalog unavailable"),
        )
        val app = object : NavigationApplication(listOf(rootTab, childTab)) {
            override suspend fun returnToParent(source: AgentPageActionTarget) {
                assertSame(childTab, source.tab)
                assertSame(childAgent, source.agent)
                assertTrue(source.isCurrent())
                selectTab(rootTab)
                sidebarState.value = initial
            }
        }
        val childTarget = AgentPageActionTarget(childTab, childAgent) { app.navigation.value.selectedTab === childTab }
        val vm = object : SubagentsSidebarViewModel {
            override val state = sidebarState
            override val environments = emptyFlow<List<EnvironmentDescriptor>>()
            override val includeCompleted = MutableStateFlow(true)
            var visible = false
            override fun setVisible(visible: Boolean) { this.visible = visible }
            override fun retry() { state.value = initial }
            override fun setIncludeCompleted(enabled: Boolean) {
                includeCompleted.value = enabled
                state.value = initial.copy(includeCompleted = enabled,
                    groups = listOf(TaskSessionGroup(TaskSessionStatus.Idle, if (enabled) listOf(row, failed) else listOf(row))))
            }
            override fun showMoreIdle() { updatePage(45, 5) }
            override fun showLessIdle() { updatePage(20, 30) }
            private fun updatePage(limit: Int, hidden: Int) {
                val ready = state.value as SubagentsSidebarState.Ready
                state.value = ready.copy(idleLimit = limit, hiddenIdleCount = hidden)
            }
            override fun toggleEnvironment(key: TaskEnvironmentKey) {
                val ready = state.value as SubagentsSidebarState.Ready
                val expanded = key !in ready.collapsedEnvironments
                state.value = ready.copy(collapsedEnvironments = if (expanded) ready.collapsedEnvironments + key else ready.collapsedEnvironments - key)
            }
            override suspend fun setCompletion(from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?) {
                assertSame(state.value, from)
                completions += target to outcome
            }
            override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
                assertEquals(from, state.value)
                assertEquals(child, target)
                app.navigation.value = builtInNavigation(
                    listOf(rootTab, childTab), ApplicationTabSelection.SelectedTab(1), mapOf(child to root),
                )
                state.value = SubagentsSidebarState.Ready(child, catalogFixtureRow(root, "Main"), emptyList())
                return true
            }
        }
        var collapsed = false
        var errorColor = androidx.compose.ui.graphics.Color.Unspecified
        val scene = OffscreenScene.create(width = 420, height = 440) {
            WithUiEditorSurface { MaterialTheme {
                errorColor = MaterialTheme.colorScheme.error
                Column {
                    Text(if (isUiEditorObscured()) "Editor obscured" else "Editor exposed")
                    if (app.navigation.collectAsState().value.selectedTab === childTab) {
                        AgentParentNavigation(app, childTarget, { throw it }) { label, onReturn ->
                            CompactTextButton(onReturn) { Text(label) }
                        }
                    }
                    val copy = rememberBrowserIdCopy(toastHost) { clipboard += it; true }
                    SubagentsSidebarContent(
                        vm, rememberComposeSessionGroupsRenderer(), { throw it },
                        onCopyId = { copy(it.value.toString(), "Agent ID copied") }, onCollapse = { collapsed = true },
                    )
                }
                FrontendToastOverlay(toastHost.toasts.collectAsState().value, toastHost::dismissToast, Modifier)
            } }
        }
        try {
            scene.settle { scene.hasText("Retry") && scene.hasText("Could not load subagents: catalog unavailable") }
            assertTrue(vm.visible)
            scene.click("Retry")
            scene.settle { scene.hasText("Work #2") && scene.hasText("Failed") && scene.hasText("Error") && scene.hasText("Show more (30)") }
            assertTrue(scene.hasText("Idle") && scene.hasText("Unknown"))
            assertFalse(scene.hasText("Actions") || scene.hasText("Archived"))
            val layouts = mutableListOf<TextLayoutResult>()
            val getLayout = assertNotNull(scene.text("Failed").config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
            assertTrue(getLayout(layouts))
            assertEquals(errorColor, layouts.single().layoutInput.style.color)

            scene.click("Show more (30)")
            scene.settle { scene.hasText("Show more (5)") && scene.hasText("Show less") }
            scene.click("Show less")
            scene.settle { scene.hasText("Show more (30)") && !scene.hasText("Show less") }

            scene.contextText("Work #2")
            scene.settle { scene.overlayTextFocused("Copy agent ID") && scene.hasText("Editor obscured") }
            assertTrue(scene.hasText("Agent #2") && scene.hasText("Status: Open") && scene.hasText("Environment: Unknown"))
            val openMenuTexts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue(openMenuTexts.none { '\u00B7' in it }, "Subagents menu must not render U+00B7: $openMenuTexts")
            assertFalse(scene.hasText("Rename") || scene.hasText("Archive") || scene.hasText("Unarchive") ||
                scene.hasText("Delete") || scene.hasText("Stop") || scene.hasText(rawEnvironment))
            scene.key(Key.MoveEnd)
            scene.settle { scene.overlayTextFocused("Complete as failed") }
            scene.key(Key.DirectionUp)
            scene.settle { scene.overlayTextFocused("Complete as successful") }
            sidebarState.value = initial.copy(groups = listOf(TaskSessionGroup(TaskSessionStatus.Idle, listOf(row.copy(name = "Updated work"), failed))))
            scene.settle { scene.nodes().count { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Updated work" } == true } >= 2 }
            assertTrue(scene.overlayTextFocused("Complete as successful"), "A refreshed row must keep its open menu and focus")
            scene.key(Key.Enter)
            scene.settle {
                completions == listOf(child to AgentCompletionOutcome.Success) &&
                    scene.overlayTextFocused("Updated work") && scene.hasText("Editor exposed")
            }
            scene.key(Key.F10, shift = true)
            scene.settle { scene.overlayTextFocused("Copy agent ID") }
            scene.key(Key.Enter)
            scene.settle { clipboard == listOf("2") && scene.hasText("Agent ID copied") && scene.overlayTextFocused("Updated work") }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.text("Previous work").boundsInWindow.center)
            scene.settle {
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Open menu for Previous work") == true &&
                        it.boundsInWindow.width > 1f
                }
            }
            scene.clickDescription("Open menu for Previous work")
            scene.settle { scene.hasText("Reopen") && !scene.hasText("Complete as successful") }
            assertFalse(scene.hasText("Archive") || scene.hasText("Unarchive"))
            scene.escape()
            scene.settle { scene.overlayTextFocused("Previous work") }
            scene.toggleCatalogFilter("Subagents", "Show completed")
            scene.settle { scene.hasText("Work #2") && !scene.hasText("Previous work") }
            scene.click("Work #2")
            scene.settle { scene.hasText("← Main") && scene.hasText("No subagents") }
            assertFalse(scene.hasText("Main"), "The sidebar must not render a duplicate parent row")
            val returnButton = generateSequence(scene.text("← Main")) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.RequestFocus) != null }
            assertTrue(returnButton.config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.key(Key.Enter)
            scene.settle { scene.hasText("Work #2") && !scene.hasText("← Main") }
            assertSame(rootTab, app.navigation.value.selectedTab)
            scene.clickDescription("Collapse right sidebar")
            assertTrue(collapsed)
        } finally { scene.close() }
        assertEquals(false, vm.visible)
    } }

    test("renders independent subagent badges and allows completing a running child without archive or stop") { offscreenTest {
        val runningChild = catalogFixtureRow(
            AgentId(21),
            "Running worker",
            "host",
            isChild = true,
            running = true,
            hasPendingAsk = true,
            awaitingEvent = true,
            hasError = true,
        )
        val ready = SubagentsSidebarState.Ready(
            AgentId(1),
            null,
            listOf(TaskSessionGroup(TaskSessionStatus.AwaitingReply, listOf(runningChild))),
        )
        val completions = mutableListOf<Pair<AgentId, AgentCompletionOutcome?>>()
        val vm = object : SubagentsSidebarViewModel {
            override val state = MutableStateFlow<SubagentsSidebarState>(ready)
            override val environments = emptyFlow<List<EnvironmentDescriptor>>()
            override val includeCompleted = MutableStateFlow(true)
            override fun setVisible(visible: Boolean) = Unit
            override fun retry() = Unit
            override fun setIncludeCompleted(enabled: Boolean) = Unit
            override fun showMoreIdle() = Unit
            override fun showLessIdle() = Unit
            override fun toggleEnvironment(key: TaskEnvironmentKey) = Unit
            override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId) = true
            override suspend fun setCompletion(from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?) {
                completions += target to outcome
            }
        }
        val scene = OffscreenScene.create(width = 420, height = 360) {
            MaterialTheme {
                SubagentsSidebarContent(vm, rememberComposeSessionGroupsRenderer(), { throw it })
            }
        }
        try {
            scene.settle(waitForIdle = false) {
                scene.hasText("Running worker") &&
                    scene.hasText("Awaiting reply") &&
                    scene.hasText("Awaiting event") &&
                    scene.hasText("Error")
            }
            assertFalse(scene.hasText("Archived") || scene.hasText("Scheduled"))
            scene.contextText("Running worker")
            scene.settle(waitForIdle = false) { scene.hasText("Agent #21") && scene.hasText("Complete as successful") }
            assertTrue(scene.hasText("Status: Open, Running, Awaiting reply, Awaiting event, Error"))
            assertFalse(scene.hasText("Archive") || scene.hasText("Unarchive") || scene.hasText("Rename") ||
                scene.hasText("Delete") || scene.hasText("Stop"))
            val texts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue(texts.none { '\u00B7' in it }, "Subagent UI must not render U+00B7: $texts")
            scene.click("Complete as failed")
            scene.settle(waitForIdle = false) { completions == listOf(AgentId(21) to AgentCompletionOutcome.Failure) }
        } finally { scene.close() }
    } }
}
