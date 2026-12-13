package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.createRuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.createSessionGroupsViewModel
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.ComposeBuiltInSessionConfigBody
import io.github.stream29.kodex.app.ui.compose.sessionHeaderModelSummary
import io.github.stream29.kodex.cli.app.formatCompactTokenCount
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenSessionConfigPanelTest by testSuite {
    test("ACP header prefers the model display label without exposing the binding ID") {
        val id = "344f968d-0220-4040-9a06-14e144293759"
        val runtime = RuntimeConfigurationState(RuntimeRunnerConfiguration.Acp(id, clientName = "Antigravity"))
        val runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(id))
        val modelOption = AcpConfigOption(
            "peer-specific-model-id", "Model", category = "model", currentValue = "neon",
            options = listOf(AcpConfigChoice("neon", "Gemini Neon")),
        )
        assertEquals("Provider", sessionHeaderModelSummary(runner, emptyList()))
        assertEquals("Antigravity", sessionHeaderModelSummary(runner, listOf(modelOption.copy(category = "style")), runtime))
        assertEquals("Gemini Neon", sessionHeaderModelSummary(runner.copy(lastKnownConfigOptions = listOf(modelOption)), emptyList(), runtime))
    }

    test("context counts preserve small values and compact thousands and millions") {
        assertEquals("40t", formatCompactTokenCount(40))
        assertEquals("315k", formatCompactTokenCount(315_000))
        assertEquals("1.05M", formatCompactTokenCount(1_050_000))
    }

    test("built-in session header shows model text, and the Session Config rail opens the runtime panel") {
        runtimeScene { ports, runtime, owner ->
            val base = pageAgent("config-panel", runtime, owner)
            val descriptor = EnvironmentDescriptor(
                environmentId = EnvironmentId("macbook"),
                displayName = "MacBook Pro",
                osPlatform = OsPlatform.Macos,
                hostname = "macbook.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            base.settings.value = base.settings.value.copy(cwd = AgentCwd("macbook", "/opaque/config-panel"))
            var cancels = 0
            val agent = object : AgentViewModel by base {
                override val environmentId = MutableStateFlow("macbook")
                override val environment = MutableStateFlow<EnvironmentDescriptor?>(descriptor)
                override fun cancel() { cancels++ }
            }
            val initialModel = (base.settings.value.runner as AgentRunnerSettings.Responses).providerConfig.model
            base.models.value = listOf(
                ModelInfo(initialModel, "Test", contextWindow = 320_000, effectiveContextWindowPercent = 80),
            )
            base.tokenCount.value = 64_000
            base.latestResponseTpsSample.value = ResponseTpsSample(40, 2_000_000_000)

            val session = object : NavigationSession(81, "Built-in config", agent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            val app = object : NavigationApplication(listOf(session)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            }
            app.selectTab(session)
            val sidebars = TestSidebarPreferences(SidebarSettings(rightWidth = 34, activeRight = null))
            val scene = OffscreenScene.create(width = 1280, height = 760) {
                WithUiRenderer(ConfigPanelRasterRenderer) {
                    ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.ShiftEnter), sidebars, { throw it }, { false })
                }
            }
            try {
                scene.settle("header telemetry, model text, and purified composer rendered") {
                    scene.hasDescription("Session header") &&
                        scene.hasText("MacBook Pro:config-panel") &&
                        scene.hasText("64000t/256000t(25%) 20tps") &&
                        scene.hasText("test-model medium") &&
                        scene.hasText("Send")
                }
                assertFalse(scene.hasDescription("Session config panel"))
                assertFalse(scene.hasDescription("Session settings"))
                assertFalse(scene.hasDescription("Runtime: test-model max fast"))

                base.composer.update("")
                base.turnState.value = activeTestTurnState()
                scene.settle { scene.hasComposerAction("Stop", enabled = true) }
                scene.assertOnlyComposerAction("Stop")
                base.composer.update("steer")
                scene.settle { scene.hasComposerAction("Send", enabled = true) }
                scene.assertOnlyComposerAction("Send")
                base.composer.update("")
                scene.settle { scene.hasComposerAction("Stop", enabled = true) }
                scene.click("Stop")
                assertEquals(1, cancels)
                base.turnState.value = activeTestTurnState(TurnPhase.Cancelling)
                scene.settle { scene.hasComposerAction("Stop", enabled = false) }
                base.composer.update("retain steer")
                scene.settle { scene.hasComposerAction("Send", enabled = false) }
                base.turnState.value = TurnState.NotActive
                scene.settle { scene.hasComposerAction("Send", enabled = true) }
                assertEquals("retain steer", base.composer.state.value.text)

                scene.clickDescription("Session Config")
                scene.settle("Session Config panel opens from the right rail") {
                    scene.hasDescription("Session config panel") &&
                        !scene.hasDescription("Session header") &&
                        scene.hasText("Execution") &&
                        scene.hasText("Status") &&
                        scene.hasText("Idle") &&
                        scene.hasText("Runtime") &&
                        scene.hasText("Context & Usage") &&
                        scene.hasText("Workspace") &&
                        scene.hasText("Session") &&
                        scene.hasText("64k / 256k") &&
                        scene.hasText("25%") &&
                        scene.hasText("20 tps")
                }
                assertEquals(ToolWindowId.SessionConfig, sidebars.state.value.activeRight)
                val workspace = "Working directory: MacBook Pro:/opaque/config-panel"
                val workspaceButton = scene.configWorkspace(workspace)
                assertTrue(scene.text("Execution").boundsInWindow.bottom <= scene.text("Status").boundsInWindow.top)
                assertTrue(scene.text("Status").boundsInWindow.bottom <= scene.text("Workspace").boundsInWindow.top)
                assertTrue(workspaceButton.boundsInWindow.bottom <= scene.text("Runtime").boundsInWindow.top)
                assertTrue(scene.text("Runtime").boundsInWindow.bottom <= scene.text("Questions").boundsInWindow.top)
                assertEquals("Online", workspaceButton.config.getOrNull(SemanticsProperties.StateDescription))
                assertFalse(scene.hasText("Environment"))
                assertFalse(scene.hasText("Working directory"))
                assertFalse(scene.hasText("Online"))

                // Execution status reflects live running state and predecessor-driven Error controls.
                base.turnState.value = activeTestTurnState()
                scene.settle(waitForIdle = false) {
                    scene.hasText("Running") &&
                        scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-config-stop" }
                }
                val configStop = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "session-config-stop"
                }
                val stopClick = assertNotNull(generateSequence(configStop) { it.parent }
                    .firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action })
                assertTrue(stopClick())
                assertEquals(2, cancels)
                base.turnState.value = TurnState.NotActive
                base.state.value = io.github.stream29.kodex.rpc.models.AgentStateSnapshot.Error(canResume = false, canCompact = true)
                scene.settle {
                    scene.hasText("Idle") &&
                        scene.hasText("Error") &&
                        scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-config-idle-Compact" } &&
                        scene.nodes().none { it.config.getOrNull(SemanticsProperties.TestTag) == "session-config-idle-Resume" }
                }
                base.state.value = io.github.stream29.kodex.rpc.models.AgentStateSnapshot.AssistantFinal
                scene.settle { !scene.hasText("Error") }

                // Zero-change RuntimeCascadeMenu works from the right panel and stays within window bounds.
                scene.clickDescription("Runtime: test-model max fast")
                scene.settle { scene.hasDescription("Runtime: Default") }
                scene.clickDescription("Runtime: Default")
                scene.settle { scene.hasDescription("Runtime: test-model") }
                scene.clickDescription("Runtime: test-model")
                scene.settle { scene.hasDescription("Runtime: max") }
                scene.clickDescription("Runtime: max")
                scene.settle { scene.hasDescription("Runtime: default") }
                val tierBounds = scene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime: default") == true
                }.boundsInWindow
                assertTrue(tierBounds.left >= 0f && tierBounds.right <= 1280f, "Cascade tier must stay inside viewport: $tierBounds")
                scene.clickDescription("Runtime: default")
                scene.settle { ports.tuples.size == 1 }
                assertEquals(Triple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Default), ports.tuples.single())

                // Questions uses the same cascade in the Execution section.
                scene.clickDescription("Questions: ask user")
                scene.settle { scene.hasDescription("Questions: no question") }
                scene.clickDescription("Questions: no question")
                scene.settle { ports.modes == listOf(RequestUserInputMode.NoQuestion) }

                // No middle dot anywhere in rendered UI text.
                val renderedTexts = scene.nodes().flatMap { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                }
                assertTrue(renderedTexts.none { '\u00B7' in it }, "Rendered UI must not contain U+00B7: $renderedTexts")

                // Switching right rail tool is mutually exclusive and clicking active rail collapses.
                scene.clickDescription("History Index")
                scene.settle {
                    sidebars.state.value.activeRight == ToolWindowId.HistoryIndex &&
                        !scene.hasDescription("Session config panel") &&
                        scene.hasDescription("Session header")
                }
                scene.clickDescription("Session Config")
                scene.settle {
                    sidebars.state.value.activeRight == ToolWindowId.SessionConfig &&
                        scene.hasDescription("Session config panel") &&
                        !scene.hasDescription("Session header")
                }
                scene.clickDescription("Session Config")
                scene.settle {
                    sidebars.state.value.activeRight == null &&
                        !scene.hasDescription("Session config panel") &&
                        scene.hasDescription("Session header")
                }
            } finally {
                try { scene.close() } finally { base.closeFixture() }
            }
        }
    }

    for (dark in listOf(false, true)) {
        test("workspace wraps both path separators without clipping the final directory, dark=$dark") {
            runtimeScene { _, runtime, owner ->
                val agent = pageAgent("narrow-workspace", runtime, owner)
                val path = if (dark) {
                    "C:\\workspace\\source-tree\\nested-module\\last-directory"
                } else {
                    "/workspace/source-tree/nested-module/last-directory"
                }
                val id = "private-internal-environment-id"
                agent.settings.value = agent.settings.value.copy(cwd = AgentCwd(id, path))
                val scene = OffscreenScene.create(width = 220, height = 640) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        ComposeBuiltInSessionConfigBody(agent, null, {}, {}, { throw it }, { true })
                    }
                }
                try {
                    val label = "Working directory: Unknown:$path"
                    scene.settle { scene.hasDescription(label) && scene.hasText("Unavailable") }
                    val display = "Unknown:" + path.replace("/", "/\u200B").replace("\\", "\\\u200B")
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(display).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                    val layout = layouts.single()
                    assertTrue(layout.lineCount > 1, "The path should wrap at narrow width.")
                    assertFalse(layout.hasVisualOverflow, "The whole path, including last-directory, must be visible.")
                    assertTrue(display.substring(layout.getLineStart(layout.lineCount - 1)).contains("last-directory"))
                    assertEquals("Unavailable", scene.configWorkspace(label).config.getOrNull(SemanticsProperties.StateDescription))
                    assertFalse(scene.hasText(id))
                } finally {
                    try { scene.close() } finally { agent.closeFixture() }
                }
            }
        }
    }

    test("ACP Session Config panel exposes client info, usage, dynamic configOptions, and New Session shows placeholder") {
        runtimeScene { _, runtime, owner ->
            val draftAgent = pageAgent("acp-placeholder-draft", runtime, owner)
            val draft = object : NewSessionViewModel, io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor by draftAgent {
                override val settings = MutableStateFlow(io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
                    draftAgent.settings.value.cwd, DraftProviderSelection.Selected(
                        when (val config = draftAgent.settings.value.runner.providerConfig) {
                            is AgentProviderConfig.Acp -> config
                            is AgentProviderConfig.Responses -> config.toSelection()
                        },
                    ),
                ))
                override val composer = draftAgent.composer
                override val runtimeConfiguration = runtime
                override val environments = MutableStateFlow(emptyList<EnvironmentDescriptor>())
                override val environmentId = MutableStateFlow("")
                override val submissionBlock = MutableStateFlow<String?>(null)
                override suspend fun submit(expectedRevision: Long): PersistedSessionViewModel? = null
                override fun close() = Unit
            }
            val acpOptions = listOf(
                AcpConfigOption(
                    id = "style",
                    name = "Style",
                    type = "select",
                    currentValue = "brief",
                    options = listOf(
                        AcpConfigChoice("brief", "Brief"),
                        AcpConfigChoice("full", "Full"),
                    ),
                ),
            )
            val acpRuntimePorts = RuntimePorts().apply {
                effectiveEnvironmentId.value = "local"
                acpClients.value = listOf(
                    io.github.stream29.kodex.acp.contract.AcpClientConfig(
                        id = "acp-agy",
                        name = "agy",
                        environmentId = "local",
                        command = "agy",
                        args = listOf("acp"),
                        online = true,
                        cachedConfigOptions = acpOptions,
                        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                    ),
                )
                runner.value = RuntimeRunnerConfiguration.Acp(
                    clientConfigId = "acp-agy",
                    clientName = "agy",
                    configOptions = acpOptions,
                    online = true,
                )
            }
            val acpRuntime = createRuntimeConfigurationViewModel(acpRuntimePorts, owner)
            val acpBase = pageAgent("acp-config", acpRuntime, owner)
            val committed = AgentCwd("local", "/opaque/acp-config")
            val staged = AgentCwd("private-staged-id", "/staged/checkout")
            val local = EnvironmentDescriptor(
                environmentId = EnvironmentId(committed.environmentId),
                displayName = "Local workstation",
                osPlatform = OsPlatform.Macos,
                hostname = "local.example",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val remote = local.copy(
                environmentId = EnvironmentId(staged.environmentId),
                displayName = "Remote workstation",
                status = EnvironmentStatus.Revoked,
            )
            val catalogPorts = UnifiedCatalogFixture(emptyList()).apply { environments.value = listOf(local, remote) }
            val catalog = createSessionGroupsViewModel(owner, catalogPorts, catalogPorts)
            val committedRunner = acpRuntimePorts.runner.value
            acpBase.settings.value = acpBase.settings.value.copy(
                cwd = committed,
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId = "acp-agy")),
            )
            var workspaceCancels = 0
            val acpAgent = object : AgentViewModel by acpBase {
                override val environment = MutableStateFlow<EnvironmentDescriptor?>(local)
                override val pendingWorkspace = MutableStateFlow<AgentCwd?>(null)
                override val llmRequestMeta = MutableStateFlow<LlmRequestMeta?>(
                    LlmRequestMeta.Usage(totalTokens = 40L, contextWindowTokens = 200L),
                )
                override val acpConfigOptions = MutableStateFlow(acpOptions)
                override fun cancelPendingWorkspace() {
                    workspaceCancels++
                    pendingWorkspace.value = null
                    environment.value = local
                    acpRuntimePorts.effectiveEnvironmentId.value = committed.environmentId
                    acpRuntimePorts.runner.value = committedRunner
                }
            }
            val acpSession = object : NavigationSession(82, "ACP config", acpAgent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            val app = object : NavigationApplication(listOf(acpSession)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override val newSession = draft
                override val sessionCatalog = catalog
            }
            app.selectTab(acpSession)
            val sidebars = TestSidebarPreferences(SidebarSettings(rightWidth = 34, activeRight = ToolWindowId.SessionConfig))
            val scene = OffscreenScene.create(width = 1280, height = 760) {
                WithUiRenderer(ConfigPanelRasterRenderer) {
                    ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.ShiftEnter), sidebars, { throw it }, { false })
                }
            }
            try {
                scene.settle("ACP Session Config panel renders") {
                    scene.hasDescription("Session config panel") &&
                        scene.hasText("Runtime") &&
                        scene.hasDescription("Runtime: agy / Brief") &&
                        scene.hasText("40t / 200t") &&
                        scene.hasText("Session settings")
                }
                val committedDraft = acpBase.composer.state.value
                acpAgent.pendingWorkspace.value = staged
                acpAgent.environment.value = remote
                acpRuntimePorts.effectiveEnvironmentId.value = staged.environmentId
                acpRuntimePorts.runner.value = RuntimeRunnerConfiguration.Unselected(staged.environmentId)
                val stagedLabel = "Working directory: Remote workstation:/staged/checkout"
                scene.settle {
                    scene.hasDescription(stagedLabel) && scene.hasText("Revoked") &&
                        scene.hasDescription("Runtime: Select provider") && !scene.hasText("agy / Brief") &&
                        scene.hasText("Cancel")
                }
                val stagedButton = scene.configWorkspace(stagedLabel)
                assertEquals("Revoked", stagedButton.config.getOrNull(SemanticsProperties.StateDescription))
                assertNull(stagedButton.config.getOrNull(SemanticsProperties.Disabled))
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.StateDescription) ==
                    "Revert to Local workstation:/opaque/acp-config" })
                assertFalse(scene.hasText("Questions"))
                assertTrue(scene.nodes().none { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { staged.environmentId in it.text } ||
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { staged.environmentId in it }
                })
                fun sendButton() = generateSequence(scene.text("Send")) { it.parent }
                    .first { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
                assertNotNull(sendButton().config.getOrNull(SemanticsProperties.Disabled),
                    "Send must be disabled while ACP is waiting for a provider.")
                assertEquals(committed, acpBase.settings.value.cwd)
                acpAgent.environment.value = remote.copy(status = EnvironmentStatus.Offline)
                scene.settle { scene.hasText("Offline") && !scene.hasText("Revoked") }
                acpAgent.environment.value = null
                scene.settle { scene.hasText("Unavailable") && scene.hasDescription("Working directory: Unknown:/staged/checkout") }
                scene.click("Cancel")
                scene.settle {
                    workspaceCancels == 1 && !scene.hasText("Cancel") &&
                        scene.hasDescription("Working directory: Local workstation:/opaque/acp-config") &&
                        scene.hasDescription("Runtime: agy / Brief") &&
                        scene.hasText("Send") && sendButton().config.getOrNull(SemanticsProperties.Disabled) == null
                }
                assertNull(acpAgent.pendingWorkspace.value)
                assertEquals(committedDraft, acpBase.composer.state.value)

                scene.clickDescription("Runtime: agy / Brief")
                scene.settle { scene.hasDescription("Runtime: agy") }
                scene.clickDescription("Runtime: agy")
                scene.settle { scene.hasDescription("Runtime: Full") }
                scene.clickDescription("Runtime: Full")
                scene.settle { acpRuntimePorts.acpOptions == listOf("style" to "full") }

                // Switching to New Session shows concise placeholder in right Session Config panel.
                app.navigation.value = app.navigation.value.copy(selection = ApplicationTabSelection.NewSession)
                scene.settle("New Session placeholder in Session Config") {
                    scene.hasText("New session configuration is shown directly below the composer. Send your first message to inspect and adjust live session settings here.")
                }
                assertFalse(scene.hasText("40t / 200t"))
            } finally {
                try { scene.close() } finally {
                    acpBase.closeFixture()
                    acpRuntime.close()
                    draftAgent.closeFixture()
                }
            }
        }
    }
}

private fun OffscreenScene.configWorkspace(label: String) = nodes().single {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
}

internal object ConfigPanelRasterRenderer : UiRenderer {
    @Composable override fun UiTheme(content: @Composable () -> Unit) = content()
    @Composable override fun UiColumn(content: @Composable () -> Unit) { Column { content() } }
    @Composable override fun UiActions(content: @Composable () -> Unit) { Row { content() } }
    @Composable override fun UiText(text: String, role: UiTextRole, maximumLines: Int) { Text(text, maxLines = maximumLines) }
    @Composable override fun UiProse(text: String, role: UiTextRole) { Text(text) }
    @Composable override fun UiAction(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) { Button(onClick, enabled = enabled) { Text(label) } }
    @Composable override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text("Editor: $text") }
}
