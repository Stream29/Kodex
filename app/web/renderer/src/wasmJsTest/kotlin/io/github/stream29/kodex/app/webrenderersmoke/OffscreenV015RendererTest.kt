package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.application.contract.TerminalOutputReader
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.ObservationHistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.app.AgentPageContent
import io.github.stream29.kodex.cli.app.AgentPageMeasureInputs
import io.github.stream29.kodex.cli.app.AgentPageRenderScope
import io.github.stream29.kodex.cli.app.AgentPageRenderer
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenV015RendererTest by testSuite {
    test("typed single-stream renders reasoning, commentary, final answer, and tool call args vertically without overlap") { offscreenTest {
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val base = createAgentHistoryViewModel(
            AgentHistorySource(initializedTestStorage(), MutableStateFlow(0)),
            owner,
            MutableStateFlow(false),
        )
        val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-1", 0)
        val output = HistoryStreamingOutput(
            stream = stream,
            parts = listOf(
                HistoryStreamingPart.Reasoning(0u, "Inspecting files"),
                HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Checking build status"),
                HistoryStreamingPart.Message(2u, MessagePhase.FinalAnswer, "**Done**"),
                HistoryStreamingPart.ToolCall(3u, "call-1", "shell.run", "{\"command\":\"pwd\"}"),
            ),
        )
        val streamingItemFlow = MutableStateFlow<HistoryStreamingItem?>(
            HistoryStreamingItem.Output(
                kind = HistoryStreamingKind.ToolCall,
                events = MutableSharedFlow(),
                typed = output,
            ),
        )
        val displayed = object : AgentHistoryViewModel by base {
            override val streamingItem = streamingItemFlow
            override val presentation = null
        }
        val historyState = ComposeHistoryViewState()
        val openedStreamingMenus = mutableListOf<HistoryStreamingItem.Output>()
        val scene = OffscreenScene.create(width = 640, height = 640) {
            UiTheme {
                AgentHistoryContent(
                    displayed,
                    rememberComposeHistoryListRenderer(
                        historyState,
                        onOpenStreamingMenu = { _, item, _ -> openedStreamingMenus += item },
                    ),
                    shellSessions = null,
                )
            }
        }
        try {
            scene.settle("all typed stream parts render") {
                scene.hasText("Thinking") &&
                    scene.hasText("Inspecting files") &&
                    scene.hasText("Checking build status") &&
                    scene.hasText("Assistant") &&
                    scene.hasText("Done") &&
                    scene.hasDescription("History tool: Running a command")
            }
            assertFalse(scene.hasText("Commentary"))
            val thinkingTop = scene.text("Thinking").boundsInWindow.top
            val assistantTop = scene.text("Assistant").boundsInWindow.top
            val commentaryTop = scene.text("Checking build status").boundsInWindow.top
            val doneTop = scene.text("Done").boundsInWindow.top
            val toolTop = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: Running a command") == true
            }.boundsInWindow.top
            assertTrue(thinkingTop < assistantTop, "Reasoning must appear above Assistant heading: $thinkingTop vs $assistantTop")
            assertTrue(assistantTop < commentaryTop, "Assistant heading must appear above Commentary text: $assistantTop vs $commentaryTop")
            assertTrue(commentaryTop < doneTop, "Commentary must appear above Final Answer: $commentaryTop vs $doneTop")
            assertTrue(doneTop < toolTop, "Final Answer must appear above ToolCall: $doneTop vs $toolTop")

            // Expanding tool call reveals Input section with accumulated args.
            scene.clickDescription("History tool: Running a command")
            scene.settle { scene.hasText("Input") }
            scene.click("Input")
            scene.settle { scene.hasText("{\"command\":\"pwd\"}") }

            // Typed stream is eligible for raw/rendered toggle even when last part is ToolCall.
            val currentItem = assertIs<HistoryStreamingItem.Output>(streamingItemFlow.value)
            assertTrue(historyState.canToggleStreamingMarkdown(displayed, base.historyItems.value.generation, currentItem))
            historyState.markdownModes.toggleStream(base.historyItems.value.generation, currentItem.streamIdentity())
            scene.settle { scene.hasText("**Done**") }

            // Different TurnStream identity does not inherit raw mode.
            val nextStream = TurnStream(RevertClock(0), TurnClock(2), "flow-2", 0)
            val nextOutput = HistoryStreamingOutput(
                stream = nextStream,
                parts = listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "**Fresh**")),
            )
            streamingItemFlow.value = HistoryStreamingItem.Output(
                kind = HistoryStreamingKind.Message,
                events = currentItem.events,
                typed = nextOutput,
            )
            scene.settle { scene.hasText("Fresh") && !scene.hasText("**Fresh**") }
            scene.assertNoHistoryMiddleDot()
        } finally {
            try { scene.close() } finally {
                base.close()
                owner.coroutineContext.job.cancelAndJoin()
            }
        }
    } }

    test("O-track retry and execution error render distinctly without synthetic 0s elapsed suffix") { offscreenTest {
        val retry = ObservationHistoryItemViewModel(index = 3, message = "Transient 503, retrying", retryAttempt = 2)
        val failure = ObservationHistoryItemViewModel(index = 4, message = "Upstream quota exceeded", retryAttempt = null)
        val scene = OffscreenScene.create(width = 560, height = 360) {
            UiTheme {
                Column(Modifier.fillMaxWidth()) {
                    HistoryItemContent(retry, rememberComposeHistoryItemRenderer())
                    HistoryItemContent(failure, rememberComposeHistoryItemRenderer())
                }
            }
        }
        try {
            scene.settle {
                scene.hasText("Retry 2") &&
                    scene.hasText("Transient 503, retrying") &&
                    scene.hasText("Execution error") &&
                    scene.hasText("Upstream quota exceeded")
            }
            assertFalse(scene.hasText(" +0s"), "Retry observation must not display a synthetic +0s elapsed suffix")
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "history-observation-retry" })
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "history-alert" })
            scene.assertNoHistoryMiddleDot()
        } finally { scene.close() }
    } }

    test("idle actions stay in the header and active Stop stays in the Composer") { runtimeScene { _, runtime, owner ->
        val base = pageAgent("eight-state", runtime, owner)
        val runtimeStateFlow = MutableStateFlow(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Responses(
                    providerId = "test-provider",
                    model = OpenAiModelId("test-model"),
                    reasoning = ReasoningEffort.Medium,
                    tier = ServiceTier.Default,
                    requestUserInputMode = RequestUserInputMode.AskUser,
                ),
            ),
        )
        val runtimeOverride = object : RuntimeConfigurationViewModel by runtime {
            override val state = runtimeStateFlow
        }
        val commands = mutableListOf<String>()
        val agent = object : io.github.stream29.kodex.app.agent.contract.AgentViewModel by base {
            override val runtimeConfiguration = runtimeOverride
            override fun cancel() { commands += "cancel" }
            override fun resume() { commands += "resume" }
            override fun clearPending() { commands += "clear" }
            override fun forceCompact() { commands += "compact" }
        }
        val editor = OffscreenComposerEditorRenderer()
        val scene = OffscreenScene.create(width = 420, height = 760) {
            UiTheme {
                Column(Modifier.fillMaxSize()) {
                    val graphical = rememberComposeAgentPageRenderer(
                        remember { ComposeHistoryViewState() },
                        runtimeConfiguration = runtimeStateFlow.value,
                        agent = agent,
                        sessionConfigExpanded = true,
                    )
                    val renderer = object : AgentPageRenderer by graphical {
                        @Composable
                        override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
                            graphical.Frame(inputs) { slots ->
                                WithUiRenderer(editor) {
                                    slots.Composer(agent.composer, NewLineKey.ShiftEnter, autoFocus = false)
                                }
                            }
                        }
                    }
                    AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {})
                    ComposeBuiltInSessionConfigBody(
                        agent = agent,
                        environments = null,
                        onBrowseWorkingDirectory = {},
                        onOpenSettings = {},
                        onOperationFailure = { throw it },
                        isCurrent = { true },
                    )
                }
            }
        }
        try {
            // AssistantFinal -> Compact only
            base.state.value = AgentStateSnapshot.AssistantFinal
            scene.settle {
                scene.hasText("Compact") &&
                    !scene.hasText("Resume") &&
                    !scene.hasText("Clear pending")
            }
            scene.click("Compact")

            // ToolPending -> Resume + Clear pending (no Compact)
            base.state.value = AgentStateSnapshot.ToolPending(
                listOf(PendingReadMedia("call-media", arguments = ReadMediaToolArguments("img.png"))),
            )
            scene.settle { scene.hasText("Resume") && scene.hasText("Clear pending") && !scene.hasText("Compact") }
            scene.click("Resume")
            scene.click("Clear pending")
            assertEquals(listOf("compact", "resume", "clear"), commands)

            // AwaitPending -> Clear pending only
            base.state.value = AgentStateSnapshot.AwaitPending(
                listOf(PendingAwait(
                    "await-1", arguments = AwaitEventArguments(message = "Wait for user", timeoutSeconds = 30),
                    timeoutAt = Instant.fromEpochSeconds(30),
                )),
            )
            scene.settle { scene.hasText("Clear pending") && !scene.hasText("Resume") }

            val clearClick = assertNotNull(generateSequence(scene.text("Clear pending")) { it.parent }
                .firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action })
            base.timelineCommandInProgress.value = true
            clearClick()
            assertEquals(listOf("compact", "resume", "clear"), commands)
            scene.settle {
                generateSequence(scene.text("Clear pending")) { it.parent }
                    .any { it.config.getOrNull(SemanticsProperties.Disabled) != null }
            }
            assertFalse(scene.hasText("Clear pending submitted."))
            assertFalse(scene.hasText("Clear pending outcome unknown."))
            base.timelineCommandInProgress.value = false
            base.state.value = AgentStateSnapshot.Compacted
            scene.settle { !scene.hasText("Clear pending") && !scene.hasText("Compact") }

            // Active turn -> Stop only, even if a timeline command is still in progress.
            base.composer.update("")
            base.timelineCommandInProgress.value = true
            base.turnState.value = activeTestTurnState(TurnPhase.ExecuteTool)
            scene.settle { scene.hasComposerAction("Stop", enabled = true) && !scene.hasText("Clear pending") }
            scene.assertOnlyComposerAction("Stop")
            scene.click("Stop")
            base.turnState.value = activeTestTurnState(TurnPhase.Cancelling)
            scene.settle { scene.hasComposerAction("Stop", enabled = false) }
            scene.click("Stop")
            assertEquals(listOf("compact", "resume", "clear", "cancel"), commands)
            scene.assertNoHistoryMiddleDot()
        } finally {
            try { scene.close() } finally { base.closeFixture() }
        }
    } }

    test("AgentPage header keeps a collapsed summary and reports unavailability on its warning button") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("header-feedback", runtime, owner)
        var expanded by mutableStateOf(false)
        val unavailable = io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason.ProviderUnavailable("test-provider")
        val scene = OffscreenScene.create(width = 900, height = 500) {
            UiTheme {
                val graphical = rememberComposeAgentPageRenderer(
                    remember(agent.history) { ComposeHistoryViewState() },
                    sessionConfigExpanded = expanded,
                    agent = agent,
                )
                val renderer = object : AgentPageRenderer by graphical {
                    @Composable
                    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
                        graphical.Frame(inputs) { slots ->
                            content(object : AgentPageRenderScope by slots {
                                @Composable
                                override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
                                    UiText("Composer slot")
                                }
                            })
                        }
                    }
                }
                AgentPageContent(
                    agent,
                    NewLineKey.ShiftEnter,
                    renderer,
                    onBrowseWorkingDirectory = {},
                    onOpenSettings = {},
                )
            }
        }
        try {
            scene.settle { scene.hasText("test-model medium") && scene.hasText("Unknown:header-feedback") }
            agent.executionUnavailable.value = unavailable
            scene.settle {
                scene.hasText("test-model medium") && scene.hasText("Unknown:header-feedback") &&
                    scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.StateDescription)?.contains("'test-provider'") == true
                    }
            }
            assertFalse(scene.hasText("Provider unavailable"))
            agent.executionUnavailable.value = null
            scene.settle {
                scene.hasText("test-model medium") && scene.nodes().none {
                    it.config.getOrNull(SemanticsProperties.StateDescription)?.contains("'test-provider'") == true
                }
            }
            expanded = true
            scene.settle { !scene.hasText("test-model medium") && !scene.hasText("Unknown:header-feedback") }
            scene.assertNoHistoryMiddleDot()
        } finally {
            try { scene.close() } finally { agent.closeFixture() }
        }
    } }

    test("ComposeTerminalOutput consumes T08 head/tail StdoutSlice and renders omittedBytes notice block") { offscreenTest {
        val shell = SidebarTestShell(77, "seq 1 100000", "Large output")
        val head = "HEAD_LINE_1\n".encodeToByteArray()
        val tail = "TAIL_LINE_END\n".encodeToByteArray()
        val omitted = 4096uL
        val total = head.size.toULong() + omitted + tail.size.toULong()
        shell.read = { offset, _ ->
            if (offset == 0uL) {
                StdoutSlice(
                    head = head,
                    tail = tail,
                    omittedByteCount = omitted,
                    offset = 0uL,
                    nextOffset = total,
                    totalByteCount = total,
                )
            } else {
                StdoutSlice(
                    head = byteArrayOf(),
                    tail = byteArrayOf(),
                    omittedByteCount = 0uL,
                    offset = total,
                    nextOffset = total,
                    totalByteCount = total,
                )
            }
        }
        shell.exitCode.value = 0
        val registry = object : io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry {
            override val activeSessions = MutableStateFlow<Map<Int, io.github.stream29.kodex.app.agent.contract.AgentShellSession>>(
                mapOf(77 to shell),
            )
        }
        val reader = TerminalOutputReader(shell, registry)
        val observeJob = launch { reader.observe() }
        val placement = ComposeTerminalOutputPlacement(Rect(0f, 0f, 100f, 30f), null, true, null)
        val scene = OffscreenScene.create(width = 640, height = 480) {
            UiTheme {
                ComposeTerminalOutput(
                    placement = placement,
                    title = "Large output",
                    command = "seq 1 100000",
                    output = reader.state,
                    onBack = {},
                )
            }
        }
        try {
            scene.settle("T08 head, omission notice, and tail render") {
                scene.hasText("HEAD_LINE_1") &&
                    scene.hasText("… 4096 bytes omitted by backend …") &&
                    scene.hasText("TAIL_LINE_END")
            }
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "terminal-output-omission" })
            val headY = scene.text("HEAD_LINE_1").boundsInWindow.top
            val omissionY = scene.text("… 4096 bytes omitted by backend …").boundsInWindow.top
            val tailY = scene.text("TAIL_LINE_END").boundsInWindow.top
            assertTrue(headY < omissionY && omissionY < tailY, "Expected head ($headY) < omission ($omissionY) < tail ($tailY)")
            scene.assertNoHistoryMiddleDot()
        } finally {
            observeJob.cancelAndJoin()
            scene.close()
        }
    } }

    test("FrontendToastOverlay displays TurnError notices and dismisses cleanly") { offscreenTest {
        val toastScope = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val host = FrontendToastHost(toastScope)
        host.show("Turn rejected: Backend busy", FrontendToastSeverity.Error)
        val scene = OffscreenScene.create(width = 480, height = 240) {
            UiTheme {
                val toasts by host.toasts.collectAsState()
                FrontendToastOverlay(toasts, host::dismissToast, Modifier)
            }
        }
        try {
            scene.settle { scene.hasText("Turn rejected: Backend busy") && scene.hasText("Dismiss") }
            scene.assertNoHistoryMiddleDot()
            scene.click("Dismiss")
            scene.settle { !scene.hasText("Turn rejected: Backend busy") }
        } finally {
            scene.close()
            toastScope.coroutineContext.job.cancelAndJoin()
        }
    } }
}
