package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.app.AgentRuntimeStatusContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

val offscreenWorkspaceAdmissionTest by testSuite {
    test("Session Config guards browse during core reconnect and immediately uses the new committed workspace on recovery") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("workspace-admission", runtime, owner)
            val session = object : NavigationAgentTab(71, "Workspace admission", agent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            val browsedWorkspaces = mutableListOf<AgentCwd>()
            val app = object : NavigationApplication(listOf(session)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override suspend fun openAgentWorkingDirectoryPopup(
                    target: AgentPageActionTarget,
                ): ApplicationPopupState.WorkingDirectory? {
                    browsedWorkspaces += target.agent.settings.value.cwd
                    return null
                }
            }
            app.selectTab(session)
            val sidebars = TestSidebarPreferences(SidebarSettings(activeRight = ToolWindowId.SessionConfig))
            val scene = OffscreenScene.create(width = 1040, height = 720) {
                WithUiRenderer(ConfigPanelRasterRenderer) {
                    ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.Enter), sidebars, { throw it }, { false })
                }
            }
            try {
                val initial = "Working directory: Unknown:/opaque/workspace-admission"
                scene.settle { scene.workspaceActionEnabled(initial) }
                scene.clickDescription(initial)
                val original = agent.settings.value.cwd
                scene.settle { browsedWorkspaces == listOf(original) }
                val retainedAction = assertNotNull(scene.workspaceButton(initial)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
                agent.coreSync.value = AgentCoreSyncState.Reconnecting
                retainedAction()
                scene.settle {
                    !scene.hasText("Reconnecting…") && scene.hasDescription(initial) && !scene.workspaceActionEnabled(initial)
                }
                scene.clickDescription(initial)
                scene.advance()
                assertEquals(listOf(original), browsedWorkspaces)

                val committed = AgentCwd("unregistered-private-id", "/workspace/confirmed")
                agent.settings.value = agent.settings.value.copy(cwd = committed)
                agent.coreSync.value = AgentCoreSyncState.Ready
                val updated = "Working directory: Unknown:/workspace/confirmed"
                // The open Config panel replaces the collapsed header summary with the full workspace path.
                scene.settle { scene.workspaceActionEnabled(updated) && !scene.hasText("Unknown:confirmed") }
                scene.clickDescription(updated)
                scene.settle { browsedWorkspaces == listOf(original, committed) }
                scene.assertNoWorkspaceRetry()
                assertFalse(scene.hasDescription(initial))
            } finally {
                try { scene.close() } finally { agent.closeFixture() }
            }
        }
    }

    test("shared active-session status disables browse while the core is busy and restores it on Ready") {
        runtimeScene { _, runtime, owner ->
            val base = pageAgent("status-admission", runtime, owner)
            val agent: AgentViewModel = base
            var browseCalls = 0
            val scene = OffscreenScene.create(width = 360, height = 240) {
                AgentRuntimeStatusContent(
                    viewModel = agent,
                    state = base.state.value,
                    turnState = TurnState.NotActive,
                    settings = base.settings.value,
                    metrics = null,
                    renderer = rememberComposeAgentStatusRenderer(),
                    onBrowseWorkingDirectory = { browseCalls++ },
                    onOpenSettings = {},
                )
            }
            try {
                val label = "Working directory: Unknown:/opaque/status-admission"
                scene.settle { scene.workspaceActionEnabled(label) }
                val retainedAction = assertNotNull(scene.workspaceButton(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
                base.coreSync.value = AgentCoreSyncState.Busy
                retainedAction()
                scene.settle {
                    !scene.hasText("Backend busy; reconnecting…") && scene.hasDescription(label) && !scene.workspaceActionEnabled(label)
                }
                scene.clickDescription(label)
                scene.advance()
                assertEquals(0, browseCalls)
                scene.assertNoWorkspaceRetry()
                base.coreSync.value = AgentCoreSyncState.Ready
                scene.settle { scene.workspaceActionEnabled(label) }
                scene.clickDescription(label)
                assertEquals(1, browseCalls)
            } finally {
                try { scene.close() } finally { base.closeFixture() }
            }
        }
    }
}

private fun OffscreenScene.workspaceButton(label: String) = nodes().firstOrNull {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
}

private fun OffscreenScene.workspaceActionEnabled(label: String) = workspaceButton(label)?.let {
    it.config.getOrNull(SemanticsProperties.Disabled) == null &&
        it.config.getOrNull(SemanticsActions.OnClick)?.action != null
} == true

private fun OffscreenScene.assertNoWorkspaceRetry() {
    assertFalse(hasText("Workspace unsynced"))
    assertFalse(hasText("Refreshing workspace…"))
    assertFalse(hasText("Retry"))
}
