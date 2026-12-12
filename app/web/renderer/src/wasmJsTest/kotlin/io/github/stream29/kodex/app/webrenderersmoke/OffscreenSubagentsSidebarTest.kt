package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.ui.compose.CompactTextButton
import io.github.stream29.kodex.app.ui.compose.SubagentsSidebarRenderer
import io.github.stream29.kodex.cli.app.AgentParentNavigation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

val offscreenSubagentsSidebarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("renders sidebar states and activates pointer and keyboard actions") { offscreenTest {
        val root = AgentId(1)
        val child = AgentId(2)
        val row = SubagentSidebarRow(child, "Work #2", "/repo", null, true, true)
        val initial = SubagentsSidebarState.Ready(root, null, listOf(SubagentSidebarGroup(SubagentGroupKind.Running, listOf(row))))
        val childAgent = NavigationAgent()
        val rootTab = NavigationSession(root.value, "Main", NavigationAgent())
        val childTab = NavigationAgentTab(child.value, "Work #2", childAgent)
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
            var visible = false
            override fun setVisible(visible: Boolean) { this.visible = visible }
            override fun retry() { state.value = initial }
            override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
                assertEquals(from, state.value)
                assertEquals(child, target)
                app.navigation.value = builtInNavigation(
                    listOf(rootTab, childTab), ApplicationTabSelection.SelectedTab(1), mapOf(child to root),
                )
                state.value = SubagentsSidebarState.Ready(child, row.copy(agentId = root, title = "Main"), emptyList())
                return true
            }
        }
        var collapsed = false
        val scene = OffscreenScene.create(width = 220, height = 230) {
            MaterialTheme {
                Column {
                    if (app.navigation.collectAsState().value.selectedTab === childTab) {
                        AgentParentNavigation(app, childTarget, { throw it }) { label, onReturn ->
                            CompactTextButton(onReturn) { Text(label) }
                        }
                    }
                    SubagentsSidebarRenderer(vm, { throw it }, { collapsed = true })
                }
            }
        }
        fun OffscreenScene.tagged(tag: String) = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
        try {
            scene.settle { scene.hasText("Retry") && scene.hasText("Could not load subagents: catalog unavailable") }
            assertTrue(vm.visible)
            scene.click("Retry")
            scene.settle { scene.hasText("Work #2") }
            assertTrue(scene.hasText("Running"))
            assertTrue(scene.hasText("Completed"))
            scene.click("Work #2")
            scene.settle { scene.hasText("← Main") && scene.hasText("No subagents yet") }
            scene.settle { scene.tagged("subagents-list").config.getOrNull(SemanticsProperties.Focused) == true }
            assertFalse(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "subagents-parent" })
            val returnButton = generateSequence(scene.text("← Main")) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.RequestFocus) != null }
            assertTrue(returnButton.config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.key(Key.Enter)
            scene.settle { scene.hasText("Work #2") && !scene.hasText("← Main") }
            assertSame(rootTab, app.navigation.value.selectedTab)
            assertTrue(scene.tagged("subagents-list").config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.key(Key.Escape)
            assertTrue(collapsed)
        } finally { scene.close() }
        assertEquals(false, vm.visible)
    } }
}
