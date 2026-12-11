package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.formatWorkspaceUnsyncedSummary
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.app.AgentRuntimeStatusContent
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenWorkspaceSyncTest by testSuite {
    test("unsynced workspace preserves last confirmed view, shows local retry, guards directory browse, and keeps session interactive") {
        runtimeScene { _, runtime, owner ->
            val base = pageAgent("sync", runtime, owner).also {
                it.state.value = AgentStateSnapshot.UserMessage
            }
            val descriptor = EnvironmentDescriptor(
                environmentId = EnvironmentId("macbook"),
                displayName = "MacBook Pro",
                osPlatform = OsPlatform.Macos,
                hostname = "macbook.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val workspaceFlow = MutableStateFlow<AgentCwd?>(
                AgentCwd("macbook", "/workspace/app"),
            )
            val syncStateFlow = MutableStateFlow<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced)
            var retryCalls = 0
            var resumeCalls = 0
            val agent = object : AgentViewModel by base {
                override val environmentId = MutableStateFlow("macbook")
                override val environment = MutableStateFlow<EnvironmentDescriptor?>(descriptor)
                override val workspace = workspaceFlow
                override val workspaceSyncState = syncStateFlow
                override fun retryWorkspaceSync() {
                    retryCalls++
                }
                override fun resume() {
                    resumeCalls++
                }
            }
            val session = object : NavigationSession(71, "Workspace sync session", agent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            var browseCalls = 0
            val app = object : NavigationApplication(listOf(session)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override suspend fun openAgentWorkingDirectoryPopup(
                    target: AgentPageActionTarget,
                ): ApplicationPopupState.WorkingDirectory? {
                    browseCalls++
                    return null
                }
            }
            app.selectTab(session)
            val failures = mutableListOf<Throwable>()
            val sidebars = TestSidebarPreferences(
                SidebarSettings(leftWidth = 12, rightWidth = 30, activeRight = ToolWindowId.SessionConfig),
            )
            val newLineKey = MutableStateFlow(NewLineKey.Enter)
            val editorState = WorkspaceSyncEditorProbe()
            val scene = OffscreenScene.create(width = 1040, height = 720) {
                WithUiRenderer(WorkspaceSyncRasterRenderer(editorState)) {
                    ComposeApplicationScreen(app, newLineKey, sidebars, failures::add, { false })
                }
            }
            fun workspaceButton(label: String): SemanticsNode = scene.nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.contains("Working directory: $label") == true
            }
            fun retryButton(): SemanticsNode = scene.nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.contains("Retry workspace sync") == true
            }
            try {
                val initialWorkspace = "MacBook Pro: /workspace/app"
                scene.settle("initial synced session rendered") {
                    scene.hasText("History sync") &&
                        scene.hasText("Composer editor") &&
                        scene.hasText(initialWorkspace)
                }
                assertFalse(scene.hasDescription("Retry workspace sync"))
                assertNull(workspaceButton(initialWorkspace).config.getOrNull(SemanticsProperties.Disabled))
                scene.clickDescription("Working directory: $initialWorkspace")
                scene.settle("synced workspace browse opens") { browseCalls == 1 }

                val unsynced = AgentWorkspaceSyncState.Unsynced(
                    detail = "Workspace refresh failed (Busy, request req-42).",
                    errorCode = "BUSY",
                    requestId = "req-42",
                )
                val expectedSummary = formatWorkspaceUnsyncedSummary(unsynced)
                assertEquals("Workspace unsynced (BUSY, req req-42)", expectedSummary)
                syncStateFlow.value = unsynced
                scene.settle("unsynced state shown without disrupting session") {
                    scene.hasText(initialWorkspace) &&
                        scene.hasText(expectedSummary) &&
                        scene.hasText("Retry") &&
                        workspaceButton(initialWorkspace).config.getOrNull(SemanticsProperties.Disabled) != null
                }
                assertEquals(
                    "Online, Unsynced",
                    workspaceButton(initialWorkspace).config.getOrNull(SemanticsProperties.StateDescription),
                )
                // History, composer, and runtime controls stay visible and interactive while unsynced.
                assertTrue(scene.hasText("History sync"))
                assertTrue(scene.hasText("Composer editor"))
                assertTrue(editorState.enabled && !editorState.readOnly)
                assertEquals("retained sync", agent.composer.state.value.text)
                agent.composer.update("draft while unsynced")
                assertEquals("draft while unsynced", agent.composer.state.value.text)
                scene.click("Resume")
                scene.settle("runtime control remains interactive while unsynced") { resumeCalls == 1 }

                // Clicking the disabled workspace button must not trigger directory editing.
                scene.clickDescription("Working directory: $initialWorkspace")
                scene.advance()
                assertEquals(1, browseCalls)

                // Clicking inline Retry invokes retryWorkspaceSync().
                assertNull(retryButton().config.getOrNull(SemanticsProperties.Disabled))
                scene.clickDescription("Retry workspace sync")
                scene.settle("retry invoked") { retryCalls == 1 }

                // Transitioning to Refreshing shows subtle refreshing state and blocks duplicate retry clicks.
                val retainedRetryAction = assertNotNull(retryButton().config.getOrNull(SemanticsActions.OnClick)?.action)
                syncStateFlow.value = AgentWorkspaceSyncState.Refreshing
                scene.settle("refreshing state shown") {
                    scene.hasText(initialWorkspace) &&
                        scene.hasText("Refreshing workspace…") &&
                        !scene.hasText(expectedSummary) &&
                        retryButton().config.getOrNull(SemanticsProperties.Disabled) != null
                }
                assertEquals(
                    "Online, Refreshing",
                    workspaceButton(initialWorkspace).config.getOrNull(SemanticsProperties.StateDescription),
                )
                scene.clickDescription("Retry workspace sync")
                retainedRetryAction()
                scene.clickDescription("Working directory: $initialWorkspace")
                scene.advance()
                assertEquals(1, retryCalls, "Refreshing must disable duplicate retry invocations.")
                assertEquals(1, browseCalls, "Refreshing must keep directory editing disabled until Synced.")

                // Returning to Synced clears the warning and re-enables directory change on the confirmed workspace.
                val updatedWorkspace = "MacBook Pro: /workspace/updated"
                workspaceFlow.value = AgentCwd("macbook", "/workspace/updated")
                syncStateFlow.value = AgentWorkspaceSyncState.Synced
                scene.settle("synced state restored") {
                    scene.hasText(updatedWorkspace) &&
                        !scene.hasText(expectedSummary) &&
                        !scene.hasText("Refreshing workspace…") &&
                        !scene.hasDescription("Retry workspace sync") &&
                        workspaceButton(updatedWorkspace).config.getOrNull(SemanticsProperties.Disabled) == null
                }
                assertEquals(
                    "Online",
                    workspaceButton(updatedWorkspace).config.getOrNull(SemanticsProperties.StateDescription),
                )
                scene.clickDescription("Working directory: $updatedWorkspace")
                scene.settle("directory browse re-enabled after sync") { browseCalls == 2 }
                assertTrue(failures.isEmpty(), "No unhandled failures expected: $failures")
                scene.frame()
            } finally {
                try { scene.close() } finally { base.closeFixture() }
            }
            assertEquals(0, base.closeCount)
        }
    }

    for (dark in listOf(false, true)) {
        test("workspace sync warning and retry remain bounded and visibly distinct at narrow width dark=$dark") {
            runtimeScene { _, child, _ ->
                val agent = WorkspaceSyncStatusAgent(child)
                var syncState by mutableStateOf<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced)
                var retryCalls = 0
                var browseCalls = 0
                val descriptor = EnvironmentDescriptor(
                    environmentId = EnvironmentId("linux-box"),
                    displayName = "Linux Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "linux.local",
                    capabilities = EnvironmentCapabilities(),
                    status = EnvironmentStatus.Online,
                )
                val scene = OffscreenScene.create(width = 360, height = 240) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        Box(Modifier.width(360.dp)) {
                            AgentRuntimeStatusContent(
                                viewModel = agent,
                                state = AgentStateSnapshot.AssistantFinal,
                                turnState = TurnState.NotActive,
                                settings = KodexAgentSettings(
                                    cwd = AgentCwd("linux-box", "/repo/kodex"),
                                    runner = AgentRunnerSettings.Responses(
                                        AgentProviderConfig.Responses(
                                            providerId = "test-provider",
                                            model = checkNotNull(child.state.value.responsesConfiguration).model,
                                        ),
                                    ),
                                ),
                                metrics = AgentStatusMetrics(12L, null, null),
                                renderer = rememberComposeAgentStatusRenderer(
                                    workspaceSyncState = syncState,
                                    onRetryWorkspaceSync = { retryCalls++ },
                                ),
                                onBrowseWorkingDirectory = { browseCalls++ },
                                onOpenSettings = {},
                                environmentId = "linux-box",
                                environment = descriptor,
                            )
                        }
                    }
                }
                try {
                    val workspaceLabel = "Linux Box: /repo/kodex"
                    scene.settle { scene.hasText(workspaceLabel) }
                    val syncedRaster = scene.frame()

                    val unsynced = AgentWorkspaceSyncState.Unsynced(
                        detail = "Workspace refresh failed (Unconfirmed).",
                        errorCode = "UNCONFIRMED",
                        requestId = null,
                    )
                    syncState = unsynced
                    scene.settle { scene.hasText("Workspace unsynced (UNCONFIRMED)") && scene.hasText("Retry") }
                    val unsyncedRaster = scene.frame()
                    assertFalse(syncedRaster.contentEquals(unsyncedRaster), "Unsynced state must visibly update status bar.")
                    val retryBounds = scene.text("Retry").boundsInWindow
                    assertTrue(
                        retryBounds.left >= 0f && retryBounds.right <= 360f && retryBounds.width > 0f && retryBounds.height > 0f,
                        "Retry button must remain visible within narrow 360px width: $retryBounds",
                    )
                    scene.click("Retry")
                    scene.settle { retryCalls == 1 }
                    scene.clickDescription("Working directory: $workspaceLabel")
                    scene.advance()
                    assertEquals(0, browseCalls)

                    syncState = AgentWorkspaceSyncState.Refreshing
                    scene.settle { scene.hasText("Refreshing workspace…") && !scene.hasText("Workspace unsynced (UNCONFIRMED)") }
                    val refreshingRaster = scene.frame()
                    assertFalse(unsyncedRaster.contentEquals(refreshingRaster), "Refreshing state must visibly update status bar.")
                    scene.click("Retry")
                    scene.advance()
                    assertEquals(1, retryCalls)

                    syncState = AgentWorkspaceSyncState.Synced
                    scene.settle { !scene.hasText("Refreshing workspace…") && !scene.hasDescription("Retry workspace sync") }
                    scene.clickDescription("Working directory: $workspaceLabel")
                    scene.settle { browseCalls == 1 }
                } finally { scene.close() }
            }
        }
    }
}

private class WorkspaceSyncStatusAgent(
    override val runtimeConfiguration: io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel,
) : SidebarTestAgent()

private class WorkspaceSyncEditorProbe {
    var enabled: Boolean = false
    var readOnly: Boolean = true
}

private class WorkspaceSyncRasterRenderer(
    private val probe: WorkspaceSyncEditorProbe,
) : UiRenderer {
    @Composable override fun UiTheme(content: @Composable () -> Unit) = content()
    @Composable override fun UiColumn(content: @Composable () -> Unit) { Column { content() } }
    @Composable override fun UiActions(content: @Composable () -> Unit) { Row { content() } }
    @Composable override fun UiText(text: String, role: UiTextRole, maximumLines: Int) {
        Text(text, maxLines = maximumLines)
    }
    @Composable override fun UiProse(text: String, role: UiTextRole) { Text(text) }
    @Composable override fun UiAction(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) { Button(onClick, enabled = enabled) { Text(label) } }
    @Composable override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) {
        probe.enabled = enabled
        probe.readOnly = readOnly
        Text("Composer editor")
    }
    @Composable override fun TextInputFrame(label: String, content: @Composable () -> Unit) = content()
}
