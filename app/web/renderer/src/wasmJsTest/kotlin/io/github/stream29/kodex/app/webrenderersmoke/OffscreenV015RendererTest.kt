@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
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
import io.github.stream29.kodex.history.testing.historyProjection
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
            AgentHistorySource(initializedTestStorage().historyProjection()),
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

    test("Session Config Execution reflects live runtime state and controls, while active Stop also stays in the Composer") { runtimeScene { _, runtime, owner ->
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
        val scene = OffscreenScene.create(width = 900, height = 700) {
            UiTheme {
                Row(Modifier.fillMaxSize()) {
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
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {})
                    }
                    Box(Modifier.width(300.dp).fillMaxHeight()) {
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
        }
        fun taggedNode(tag: String) = scene.nodes().singleOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag
        }
        fun taggedDisabled(tag: String): Boolean {
            val node = taggedNode(tag) ?: return false
            fun hasDisabled(current: SemanticsNode): Boolean =
                current.config.getOrNull(SemanticsProperties.Disabled) != null || current.children.any(::hasDisabled)
            return generateSequence(node) { it.parent }.any { it.config.getOrNull(SemanticsProperties.Disabled) != null } ||
                hasDisabled(node)
        }
        fun clickTagged(tag: String) {
            val node = assertNotNull(taggedNode(tag))
            val position = node.boundsInWindow.center
            scene.scene.sendPointerEvent(
                PointerEventType.Press, position,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
            )
            scene.scene.sendPointerEvent(
                PointerEventType.Release, position,
                buttons = PointerButtons(), button = PointerButton.Primary,
            )
        }
        try {
            // AssistantFinal -> Idle + Compact only in Session Config; expanded skips the Session header bar.
            base.state.value = AgentStateSnapshot.AssistantFinal
            scene.settle {
                scene.hasText("Idle") &&
                    taggedNode("session-config-idle-Compact") != null &&
                    !scene.hasText("Resume") &&
                    !scene.hasText("Clear pending")
            }
            assertFalse(scene.hasDescription("Session header"), "Expanded Session Config must skip the blank header bar")
            clickTagged("session-config-idle-Compact")

            // ToolPending -> Idle + Pending tools + Resume + Clear pending (no Compact)
            base.state.value = AgentStateSnapshot.ToolPending(
                listOf(PendingReadMedia("call-media", arguments = ReadMediaToolArguments("img.png"))),
            )
            scene.settle {
                scene.hasText("Pending tools") &&
                    taggedNode("session-config-idle-Resume") != null &&
                    taggedNode("session-config-idle-ClearPending") != null &&
                    taggedNode("session-config-idle-Compact") == null
            }
            clickTagged("session-config-idle-Resume")
            clickTagged("session-config-idle-ClearPending")
            assertEquals(listOf("compact", "resume", "clear"), commands)

            // AwaitPending -> Idle + Awaiting event + Clear pending only
            base.state.value = AgentStateSnapshot.AwaitPending(
                listOf(PendingAwait(
                    "await-1", arguments = AwaitEventArguments(message = "Wait for user", timeoutSeconds = 30),
                    timeoutAt = Instant.fromEpochSeconds(30),
                )),
            )
            scene.settle {
                scene.hasText("Awaiting event") &&
                    taggedNode("session-config-idle-ClearPending") != null &&
                    taggedNode("session-config-idle-Resume") == null
            }

            val clearClick = assertNotNull(generateSequence(scene.text("Clear pending")) { it.parent }
                .firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action })
            base.timelineCommandInProgress.value = true
            clearClick()
            assertEquals(listOf("compact", "resume", "clear"), commands)
            scene.settle { taggedDisabled("session-config-idle-ClearPending") }
            assertFalse(scene.hasText("Clear pending submitted."))
            assertFalse(scene.hasText("Clear pending outcome unknown."))
            base.timelineCommandInProgress.value = false

            // Error predecessor combinations: Empty+Error / Compacted+Error, AssistantFinal+Error, Resume-only, Both.
            base.state.value = AgentStateSnapshot.Error(canResume = false, canCompact = false)
            scene.settle {
                scene.hasText("Error") &&
                    taggedNode("session-config-idle-Resume") == null &&
                    taggedNode("session-config-idle-Compact") == null &&
                    taggedNode("session-config-idle-ClearPending") == null
            }
            base.state.value = AgentStateSnapshot.Error(canResume = false, canCompact = true)
            scene.settle {
                scene.hasText("Error") &&
                    taggedNode("session-config-idle-Resume") == null &&
                    taggedNode("session-config-idle-Compact") != null
            }
            base.state.value = AgentStateSnapshot.Error(canResume = true, canCompact = false)
            scene.settle {
                scene.hasText("Error") &&
                    taggedNode("session-config-idle-Resume") != null &&
                    taggedNode("session-config-idle-Compact") == null
            }
            base.state.value = AgentStateSnapshot.Error(canResume = true, canCompact = true)
            scene.settle {
                scene.hasText("Error") &&
                    taggedNode("session-config-idle-Resume") != null &&
                    taggedNode("session-config-idle-Compact") != null
            }

            // Compacted -> Idle without idle controls; independent requestUserInput surfaces Awaiting reply.
            base.state.value = AgentStateSnapshot.Compacted
            scene.settle {
                !scene.hasText("Error") &&
                    taggedNode("session-config-idle-ClearPending") == null &&
                    taggedNode("session-config-idle-Compact") == null &&
                    taggedNode("session-config-idle-Resume") == null
            }
            base.inputPorts.pending.value = inputEvent(io.github.stream29.kodex.agentstorage.cleanmodels.AskId(99))
            scene.settle { scene.hasText("Awaiting reply") }
            base.inputPorts.pending.value = null
            scene.settle { !scene.hasText("Awaiting reply") }

            // Active turn -> Running + Stop in both Session Config and Composer, even if a timeline command is in progress.
            base.composer.update("")
            base.timelineCommandInProgress.value = true
            base.turnState.value = activeTestTurnState(TurnPhase.ExecuteTool)
            scene.settle(waitForIdle = false) {
                scene.hasText("Running") &&
                    scene.hasComposerAction("Stop", enabled = true) &&
                    taggedNode("session-config-stop") != null &&
                    !taggedDisabled("session-config-stop") &&
                    taggedNode("session-config-idle-ClearPending") == null
            }
            val composerStop = scene.assertOnlyComposerAction("Stop")
            clickTagged("session-config-stop")
            assertTrue(assertNotNull(composerStop.config.getOrNull(SemanticsActions.OnClick)?.action)())
            base.turnState.value = activeTestTurnState(TurnPhase.Cancelling)
            scene.settle {
                scene.hasText("Cancelling") &&
                    scene.hasComposerAction("Stop", enabled = false) &&
                    taggedDisabled("session-config-stop")
            }
            clickTagged("session-config-stop")
            assertEquals(listOf("compact", "resume", "clear", "cancel", "cancel"), commands)
            scene.assertNoHistoryMiddleDot()
        } finally {
            try { scene.close() } finally { base.closeFixture() }
        }
    } }

    test("AgentPage header keeps a collapsed summary without idle buttons and skips rendering when Session Config expands") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("header-feedback", runtime, owner)
        agent.state.value = AgentStateSnapshot.UserMessage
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
            scene.settle { scene.hasDescription("Session header") && scene.hasText("test-model medium") && scene.hasText("Unknown:header-feedback") }
            assertFalse(scene.hasText("Resume") || scene.hasText("Compact") || scene.hasText("Clear pending"))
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
            scene.settle { !scene.hasDescription("Session header") && !scene.hasText("test-model medium") && !scene.hasText("Unknown:header-feedback") }
            scene.assertNoHistoryMiddleDot()
        } finally {
            try { scene.close() } finally { agent.closeFixture() }
        }
    } }

    test("ComposeTerminalOutput consumes G67 head/tail StdoutSlice and renders an omission notice") { offscreenTest {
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
        shell.lifecycle.value = io.github.stream29.kodex.rpc.models.TerminalLifecycle.Exited(0)
        val reader = TerminalOutputReader(shell)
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
            scene.settle("G67 head, omission notice, and tail render") {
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
