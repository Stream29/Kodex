package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.createRuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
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
        assertEquals("ACP", sessionHeaderModelSummary(runner, emptyList()))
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
            var cancels = 0
            var compacts = 0
            val agent = object : AgentViewModel by base {
                override val environmentId = MutableStateFlow("macbook")
                override val environment = MutableStateFlow<EnvironmentDescriptor?>(descriptor)
                override fun cancel() { cancels++ }
                override fun forceCompact() { compacts++ }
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
                        scene.hasText("64000t/256000t(25%) 20tps") &&
                        scene.hasText("test-model medium") &&
                        scene.hasText("Send")
                }
                assertFalse(scene.hasDescription("Session config panel"))
                assertFalse(scene.hasDescription("Session settings"))
                assertFalse(scene.hasDescription("Provider / Model: test-model max fast"))

                // Running switches purified Composer primary button from Send to Stop.
                base.turnState.value = activeTestTurnState()
                scene.settle { scene.hasText("Stop") && !scene.hasText("Send") }
                scene.click("Stop")
                assertEquals(1, cancels)
                base.turnState.value = TurnState.NotActive
                scene.settle { scene.hasText("Send") }

                scene.clickDescription("Session Config")
                scene.settle("Session Config panel opens from the right rail") {
                    scene.hasDescription("Session config panel") &&
                        scene.hasText("Runtime") &&
                        scene.hasText("Context & Usage") &&
                        scene.hasText("Workspace") &&
                        scene.hasText("Session") &&
                        scene.hasText("64k / 256k") &&
                        scene.hasText("25%") &&
                        scene.hasText("20 tps")
                }
                assertEquals(ToolWindowId.SessionConfig, sidebars.state.value.activeRight)

                // Zero-change RuntimeCascadeMenu works from the right panel and stays within window bounds.
                scene.clickDescription("Provider / Model: test-model max fast")
                scene.settle { scene.hasDescription("Provider / Model: Default") }
                scene.clickDescription("Provider / Model: Default")
                scene.settle { scene.hasDescription("Provider / Model: test-model") }
                scene.clickDescription("Provider / Model: test-model")
                scene.settle { scene.hasDescription("Provider / Model: max") }
                scene.clickDescription("Provider / Model: max")
                scene.settle { scene.hasDescription("Provider / Model: default") }
                val tierBounds = scene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Provider / Model: default") == true
                }.boundsInWindow
                assertTrue(tierBounds.left >= 0f && tierBounds.right <= 1280f, "Cascade tier must stay inside viewport: $tierBounds")
                scene.clickDescription("Provider / Model: default")
                scene.settle { ports.tuples.size == 1 }
                assertEquals(Triple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Default), ports.tuples.single())

                // Questions menu works directly inside Runtime section.
                scene.clickDescription("Questions: ask user")
                scene.settle { scene.hasDescription("Questions: no question") }
                scene.clickDescription("Questions: no question")
                scene.settle { ports.modes == listOf(RequestUserInputMode.NoQuestion) }

                // Compact button inside Context & Usage triggers forceCompact.
                scene.click("Compact")
                assertEquals(1, compacts)

                // No middle dot anywhere in rendered UI text.
                val renderedTexts = scene.nodes().flatMap { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                }
                assertTrue(renderedTexts.none { '\u00B7' in it }, "Rendered UI must not contain U+00B7: $renderedTexts")

                // Switching right rail tool is mutually exclusive and clicking active rail collapses.
                scene.clickDescription("History Index")
                scene.settle { sidebars.state.value.activeRight == ToolWindowId.HistoryIndex && !scene.hasDescription("Session config panel") }
                scene.clickDescription("Session Config")
                scene.settle { sidebars.state.value.activeRight == ToolWindowId.SessionConfig && scene.hasDescription("Session config panel") }
                scene.clickDescription("Session Config")
                scene.settle { sidebars.state.value.activeRight == null && !scene.hasDescription("Session config panel") }
            } finally {
                try { scene.close() } finally { base.closeFixture() }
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
            acpBase.settings.value = acpBase.settings.value.copy(
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId = "acp-agy")),
            )
            val acpAgent = object : AgentViewModel by acpBase {
                override val llmRequestMeta = MutableStateFlow<LlmRequestMeta?>(
                    LlmRequestMeta.Usage(totalTokens = 40L, contextWindowTokens = 200L),
                )
                override val acpConfigOptions = MutableStateFlow(acpOptions)
            }
            val acpSession = object : NavigationSession(82, "ACP config", acpAgent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            val app = object : NavigationApplication(listOf(acpSession)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override val newSession = draft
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
                        scene.hasDescription("Provider / Model: agy / Brief") &&
                        scene.hasText("40t / 200t") &&
                        scene.hasText("Session settings")
                }
                scene.clickDescription("Provider / Model: agy / Brief")
                scene.settle { scene.hasDescription("Provider / Model: agy") }
                scene.clickDescription("Provider / Model: agy")
                scene.settle { scene.hasDescription("Provider / Model: Full") }
                scene.clickDescription("Provider / Model: Full")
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

private object ConfigPanelRasterRenderer : UiRenderer {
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
    @Composable override fun TextInputFrame(label: String, content: @Composable () -> Unit) = content()
}
