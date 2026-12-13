package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import kotlin.test.*
import kotlin.time.Instant

val offscreenAgentPageTest by testSuite {
    test("Composer replaces Stop with Send while steering and restores Stop after the 202") { runtimeScene { _, runtime, owner ->
        val base = pageAgent("send", runtime, owner)
        base.turnState.value = activeTestTurnState(TurnPhase.Compacting)
        base.composer.update(" ")
        val receipt = CompletableDeferred<Unit>()
        base.submitReceipt = receipt
        var cancels = 0
        val agent = object : AgentViewModel by base {
            override fun cancel() { cancels++ }
        }
        val editor = OffscreenComposerEditorRenderer()
        val colors = lightColorScheme()
        val scene = OffscreenScene.create {
            val renderer = rememberComposeAgentPageRenderer(remember { ComposeHistoryViewState() }, agent = agent)
            MaterialTheme(colorScheme = colors) {
                WithUiRenderer(editor) { AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {}) }
            }
        }
        try {
            scene.settle { scene.hasComposerAction("Stop", enabled = true) }
            val stop = scene.assertOnlyComposerAction("Stop")
            val pixels = scene.frame().decodeToImageBitmap().toPixelMap()
            val bounds = stop.boundsInWindow
            assertTrue(
                (bounds.top.toInt() until bounds.bottom.toInt()).any { y ->
                    (bounds.left.toInt() until bounds.right.toInt()).any { x ->
                        pixels[x, y].toArgb() == colors.errorContainer.toArgb()
                    }
                },
                "The enabled Stop fill must use the theme's error container.",
            )
            scene.clickDescription(RasterComposerLabel)
            scene.settle { scene.composerEditor().config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.Enter)
            assertEquals(1, editor.enterAttempts)
            assertEquals(0, cancels)
            assertTrue(base.submittedDrafts.isEmpty())

            scene.editComposer("steer")
            scene.settle { scene.hasComposerAction("Send", enabled = true) }
            val staleClick = assertNotNull(scene.assertOnlyComposerAction("Send").config.getOrNull(SemanticsActions.OnClick)?.action)
            scene.editComposer("")
            staleClick()
            assertTrue(base.submittedDrafts.isEmpty())
            assertEquals(0, cancels, "A stale Send click must not become Stop.")
            scene.settle { scene.hasComposerAction("Stop", enabled = true) }
            scene.editComposer("steer")
            scene.settle { scene.hasComposerAction("Send", enabled = true) }
            scene.click("Send")
            scene.settle {
                base.submittedDrafts == listOf("steer") &&
                    base.composer.state.value.submission is ComposerSubmissionState.Submitting &&
                    scene.hasComposerAction("Send", enabled = false)
            }
            scene.assertOnlyComposerAction("Send")
            assertEquals("steer", base.composer.state.value.text)
            receipt.complete(Unit)
            scene.settle { base.composer.state.value.text.isEmpty() && scene.hasComposerAction("Stop", enabled = true) }
            scene.assertOnlyComposerAction("Stop")
        } finally {
            try { scene.close() } finally { base.closeFixture() }
        }
    } }

    test("staged workspace gates only Send and cancelling gates both actions until idle") { runtimeScene { _, runtime, owner ->
        val base = pageAgent("cancelling", runtime, owner)
        val active = activeTestTurnState()
        base.turnState.value = active
        base.composer.update("")
        var cancels = 0
        val agent = object : AgentViewModel by base {
            override val pendingWorkspace = MutableStateFlow<AgentCwd?>(AgentCwd("local", "/staged"))
            override fun cancel() { cancels++ }
        }
        val editor = OffscreenComposerEditorRenderer()
        val scene = OffscreenScene.create {
            val renderer = rememberComposeAgentPageRenderer(remember { ComposeHistoryViewState() }, agent = agent)
            WithUiRenderer(editor) { AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {}) }
        }
        try {
            scene.settle { scene.hasComposerAction("Stop", enabled = true) }
            val stopClick = assertNotNull(scene.assertOnlyComposerAction("Stop").config.getOrNull(SemanticsActions.OnClick)?.action)
            scene.editComposer("steer")
            stopClick()
            assertEquals(0, cancels, "A stale Stop click must not run after typing.")
            scene.settle { scene.hasComposerAction("Send", enabled = false) }
            scene.editComposer("")
            scene.settle { scene.hasComposerAction("Stop", enabled = true) }
            scene.click("Stop")
            assertEquals(1, cancels)
            agent.pendingWorkspace.value = null
            base.turnState.value = active.copy(phase = TurnPhase.Cancelling)
            base.composerSubmitEnabled.value = false // Models the RpcComposer gate verified in app/rpc.
            stopClick()
            assertEquals(1, cancels, "A stale Stop click must recheck the live turn phase.")
            scene.settle { scene.hasComposerAction("Stop", enabled = false) }
            scene.click("Stop")
            assertEquals(1, cancels)

            scene.editComposer("retain while cancelling")
            scene.settle { scene.hasComposerAction("Send", enabled = false) && !base.composer.state.value.submitEnabled }
            scene.assertOnlyComposerAction("Send")
            scene.click("Send")
            scene.clickDescription(RasterComposerLabel)
            scene.settle { scene.composerEditor().config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.Enter)
            assertEquals(1, editor.enterAttempts)
            assertTrue(base.submittedDrafts.isEmpty())
            assertEquals(1, cancels)
            val retained = base.composer.state.value
            base.turnState.value = TurnState.NotActive
            base.composerSubmitEnabled.value = true
            scene.settle { scene.hasComposerAction("Send", enabled = true) }
            assertEquals(retained.copy(submitEnabled = true), base.composer.state.value)

            val sendClick = assertNotNull(scene.assertOnlyComposerAction("Send").config.getOrNull(SemanticsActions.OnClick)?.action)
            base.coreSync.value = AgentCoreSyncState.Reconnecting
            sendClick()
            assertTrue(base.submittedDrafts.isEmpty(), "A stale Send click must recheck live sync.")
            scene.settle { scene.hasComposerAction("Send", enabled = false) }
        } finally {
            try { scene.close() } finally { base.closeFixture() }
        }
    } }
    test("model selection and compaction update usage without replacing the latest response speed") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("usage", runtime, owner)
        val initialRunner = agent.settings.value.runner as AgentRunnerSettings.Responses
        val first = ModelInfo(initialRunner.providerConfig.model, "First", contextWindow = 320_000, effectiveContextWindowPercent = 80)
        val second = first.copy(slug = OpenAiModelId("second"), contextWindow = 160_000)
        agent.models.value = listOf(first, second)
        agent.tokenCount.value = 64_000
        agent.latestResponseTpsSample.value = ResponseTpsSample(40, 2_000_000_000)
        val scene = OffscreenScene.create { ProbedAgentPage(agent, AgentPageProbe()) }
        try {
            scene.settle { scene.hasText("64000t/256000t(25%) 20tps") }
            agent.settings.value = agent.settings.value.copy(runner = initialRunner.copy(providerConfig = initialRunner.providerConfig.copy(model = second.slug)))
            scene.settle { scene.hasText("64000t/128000t(50%) 20tps") }
            agent.turnState.value = activeTestTurnState(TurnPhase.Compacting)
            agent.state.value = AgentStateSnapshot.Compacted
            agent.tokenCount.value = 32_000
            scene.settle { scene.hasText("32000t/128000t(25%) 20tps") }
            agent.latestResponseTpsSample.value = ResponseTpsSample(0, 1_000_000_000)
            scene.settle { scene.hasText("32000t/128000t(25%) 0tps") }
            agent.latestResponseTpsSample.value = null
            scene.settle { scene.hasText("32000t/128000t(25%)") }
            agent.tokenCount.value = null
            scene.settle { !scene.hasText("32000t/128000t(25%)") }
        } finally {
            try { scene.close() } finally { agent.closeFixture() }
        }
    } }
    test("reconnecting Agent keeps history and composer mounted and hides stale controls") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("recovery", runtime, owner)
        agent.tokenCount.value = 120L
        val probe = AgentPageProbe()
        val scene = OffscreenScene.create { ProbedAgentPage(agent, probe) }
        try {
            scene.settle { scene.hasText("History recovery") && scene.hasText("120t") && probe.canEdit }
            agent.coreSync.value = AgentCoreSyncState.Reconnecting
            scene.settle { !scene.hasText("120t") && !probe.canEdit }
            assertFalse(scene.hasText("Reconnecting…"))
            assertTrue(scene.hasText("History recovery"))
            assertSame(agent.composer, probe.composer)
            agent.composer.update("edited while disconnected")
            agent.coreSync.value = AgentCoreSyncState.Busy
            scene.settle { !probe.canEdit }
            assertFalse(scene.hasText("Backend busy; reconnecting…"))
            agent.coreSync.value = AgentCoreSyncState.Ready
            scene.settle { scene.hasText("120t") && probe.canEdit }
            assertEquals("edited while disconnected", agent.composer.state.value.text)
            assertSame(agent.history, probe.history)
            assertPageBorrowed(agent)
        } finally {
            try { scene.close() } finally { agent.closeFixture() }
        }
    } }
    test("status action preserves keyboard focus and rejects stale disabled callback") { offscreenTest {
        val enabled = mutableStateOf(true)
        var calls = 0
        val scene = OffscreenScene.create(width = 320, height = 100) {
            rememberComposeAgentStatusRenderer().Action("Stop", enabled.value) { calls++ }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> =
            listOf(node) + node.children.flatMap(::descendants)
        fun stop(): SemanticsNode = scene.nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                descendants(node).any { child ->
                    child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Stop" } == true
                }
        }
        try {
            scene.settle { scene.hasText("Stop") }
            assertTrue(stop().boundsInWindow.width >= 32f && stop().boundsInWindow.height >= 32f)
            val retained = assertNotNull(stop().config.getOrNull(SemanticsActions.OnClick)?.action)
            val unfocused = scene.frame()
            assertTrue(assertNotNull(stop().config.getOrNull(SemanticsActions.RequestFocus)?.action)())
            scene.settle { stop().config.getOrNull(SemanticsProperties.Focused) == true }
            assertFalse(unfocused.contentEquals(scene.frame()), "Keyboard focus must be visible on Stop.")
            scene.key(Key.Enter)
            scene.settle { calls == 1 }
            enabled.value = false
            scene.settle { SemanticsProperties.Disabled in stop().config }
            retained()
            assertEquals(1, calls)
        } finally { scene.close() }
    } }
    for (height in listOf(160, 240)) {
      for (scale in listOf(1f, 1.5f)) {
        test("short Agent page keeps Composer accessible without bottom Settings clutter height=$height font=$scale") { runtimeScene { _, runtime, owner ->
            val agent = pageAgent("short", runtime, owner)
            agent.inputPorts.pending.value = inputEvent(io.github.stream29.kodex.agentstorage.cleanmodels.AskId(10))
            agent.pendingSteer.value = List(6) { StableUserMessage(listOf(ContentItem.InputText("Queued $it"))) }
            val scene = OffscreenScene.create(width = 320, height = height) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    ProbedAgentPage(agent, AgentPageProbe())
                }
            }
            try {
                scene.settle { scene.hasDescription("Session header") && scene.hasText("Composer autoFocus=false") }
                assertFalse(scene.hasDescription("Session settings"))
                assertEquals("retained short", agent.composer.state.value.text)
                assertPageBorrowed(agent)
            } finally {
                try { scene.close(); assertPageBorrowed(agent) } finally { agent.closeFixture() }
            }
        } }
      }
    }
    test("ordinary Agent page fills remaining finite history without unnecessary page scroll") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("normal", runtime, owner)
        val scene = OffscreenScene.create(width = 800, height = 900) { ProbedAgentPage(agent, AgentPageProbe()) }
        try {
            scene.settle { scene.hasText("History normal") && scene.hasDescription("Agent page history") }
            assertTrue(scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Agent page history") == true
            }.boundsInWindow.height > 500)
            val historyBounds = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Agent page history") == true
            }.boundsInWindow
            val entryBounds = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History entry 1") == true
            }.boundsInWindow
            assertEquals(historyBounds.top, entryBounds.top, 1f,
                "Sparse History must start at the allocated history top")
            val outer = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Agent page") == true &&
                    it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
            }
            assertEquals(0f, outer.config[SemanticsProperties.VerticalScrollAxisRange].maxValue())
            assertTrue(scene.hasDescription("Session header"))
            assertTrue(scene.text("Composer autoFocus=true").boundsInWindow.bottom <= 900)
            assertFalse(scene.hasDescription("Session settings"))
        } finally {
            try { scene.close(); assertPageBorrowed(agent) } finally { agent.closeFixture() }
        }
    } }
    test("shared page observes one pending preview with real product History") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("first", runtime, owner)
        val probe = AgentPageProbe()
        val scene = OffscreenScene.create { ProbedAgentPage(agent, probe) }
        try {
            scene.settle { scene.hasText("History first") && scene.hasText("Composer autoFocus=true") }
            assertSame(agent.history, probe.history)
            assertSame(agent.composer, probe.composer)
            assertTrue(probe.canEdit)
            agent.pendingSteer.value = listOf(StableUserMessage(listOf(ContentItem.InputText("Queued once"))))
            scene.settle { scene.hasText("  ↳ Queued once") }
            assertEquals(1, probe.calls.count { it == "pending" })
            assertEquals(listOf("history", "pending", "composer"), probe.calls)
            assertTrue(scene.text("  ↳ Queued once").boundsInWindow.top < scene.text("Composer autoFocus=true").boundsInWindow.top)
            agent.turnState.value = activeTestTurnState()
            scene.settle { !probe.canEdit }
            agent.turnState.value = TurnState.NotActive
            agent.coreSync.value = AgentCoreSyncState.Reconnecting
            scene.settle { !probe.canEdit }
            agent.coreSync.value = AgentCoreSyncState.Ready
            agent.state.value = AgentStateSnapshot.ToolCompleted
            scene.settle { probe.canEdit }
            scene.frame()
        } finally {
            try { scene.close(); assertPageBorrowed(agent) } finally { agent.closeFixture() }
        }
    } }
    test("pending question keeps the ordinary Composer mounted without requesting its initial focus") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("pending", runtime, owner)
        val probe = AgentPageProbe()
        val scene = OffscreenScene.create { ProbedAgentPage(agent, probe) }
        try {
            scene.settle { probe.autoFocus == true }
            agent.inputPorts.pending.value = inputEvent(io.github.stream29.kodex.agentstorage.cleanmodels.AskId(20))
            scene.settle { probe.input != null && probe.autoFocus == false && scene.hasText("Scope: Which scope?") }
            assertSame(agent.composer, probe.composer)
            assertSame(agent.requestUserInput, probe.input)
            assertSame<RequestUserInputState?>(agent.requestUserInput.state.value, probe.inputState)
            assertEquals(listOf("history", "input", "composer"), probe.calls)
            assertEquals(1, probe.pendingPanels)
            agent.inputPorts.pending.value = null
            scene.settle { probe.input == null && probe.autoFocus == true }
            assertEquals(0, probe.pendingPanels)
            assertEquals("retained pending", agent.composer.state.value.text)
            scene.frame()
        } finally {
            try { scene.close(); assertPageBorrowed(agent) } finally { agent.closeFixture() }
        }
    } }
    test("replacing and temporarily unmounting a page neither redirects nor closes borrowed children") { runtimeScene { _, runtime, owner ->
        val first = pageAgent("old", runtime, owner)
        val second = pageAgent("new", runtime, owner)
        var selected by mutableStateOf(first)
        var mounted by mutableStateOf(true)
        val probe = AgentPageProbe()
        val scene = OffscreenScene.create { if (mounted) ProbedAgentPage(selected, probe) else UiText("Page unmounted") }
        try {
            scene.settle { scene.hasText("History old") }
            selected = second
            scene.settle { scene.hasText("History new") && probe.composer === second.composer }
            assertFalse(scene.hasText("History old"))
            assertPageBorrowed(first)
            mounted = false
            scene.settle { scene.hasText("Page unmounted") }
            first.composer.update("background old")
            mounted = true
            scene.settle { scene.hasText("History new") }
            assertSame(second.history, probe.history)
            assertEquals("retained new", second.composer.state.value.text)
            assertEquals("background old", first.composer.state.value.text)
            scene.frame()
        } finally {
            try { scene.close(); assertPageBorrowed(first); assertPageBorrowed(second) }
            finally { first.closeFixture(); second.closeFixture() }
        }
    } }
}

private const val RasterComposerLabel = "Raster Composer editor"

internal fun OffscreenScene.composerActionButton(label: String): SemanticsNode? = nodes().filter { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
        generateSequence(node) { it.parent }.any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Agent page") == true
        }
}.singleOrNull()?.let { text ->
    generateSequence(text) { it.parent }.firstOrNull { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
}

internal fun OffscreenScene.hasComposerAction(label: String, enabled: Boolean): Boolean =
    composerActionButton(label)?.let { (SemanticsProperties.Disabled !in it.config) == enabled } == true

internal fun OffscreenScene.assertOnlyComposerAction(label: String): SemanticsNode {
    val button = assertNotNull(composerActionButton(label))
    assertNull(composerActionButton(if (label == "Stop") "Send" else "Stop"))
    assertTrue(generateSequence(button) { it.parent }.any {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Agent page") == true
    }, "$label must be inside the Agent page body, not in the session header.")
    return button
}

private fun OffscreenScene.composerEditor(): SemanticsNode = nodes().single {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(RasterComposerLabel) == true
}

private fun OffscreenScene.editComposer(text: String) {
    assertTrue(assertNotNull(composerEditor().config.getOrNull(SemanticsActions.SetText)?.action)(AnnotatedString(text)))
}

/** Raster editor for shared Composer callbacks, not a browser DOM input test. */
internal class OffscreenComposerEditorRenderer : UiRenderer by BrowserUiRenderer {
    var enterAttempts = 0
        private set

    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean,
        readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int,
        submitKey: SubmitKey, revision: Long?,
    ) {
        BasicTextField(
            value = text,
            onValueChange = { onChange(it, it.length) },
            enabled = enabled,
            readOnly = readOnly,
            modifier = Modifier.fillMaxWidth()
                .semantics { contentDescription = RasterComposerLabel }
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && !it.isShiftPressed &&
                        submitKey == SubmitKey.Enter && enabled && !readOnly
                    ) {
                        enterAttempts++
                        onSubmit(text, cursorOffset)
                        true
                    } else false
                },
        )
    }
}

/** DOM Composer is probed as a slot here; its actual root mount/focus remains a host integration check. */
@Composable
private fun ProbedAgentPage(agent: PageTestAgent, probe: AgentPageProbe) {
    val retained = remember(agent.history) { ComposeHistoryViewState() }
    val graphical = rememberComposeAgentPageRenderer(retained)
    val renderer = object : AgentPageRenderer by graphical {
        @Composable
        override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
            probe.calls.clear()
            probe.input = null
            probe.pendingPanels = inputs.pendingToolPanelCount
            graphical.Frame(inputs) { slots ->
                content(object : AgentPageRenderScope by slots {
                    @Composable
                    override fun History(viewModel: AgentHistoryViewModel, canEdit: Boolean) {
                        probe.calls += "history"; probe.history = viewModel; probe.canEdit = canEdit
                        slots.History(viewModel, canEdit)
                    }
                    @Composable
                    override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
                        probe.calls += "input"; probe.input = viewModel; probe.inputState = state
                        slots.UserInput(viewModel, state)
                    }
                    @Composable
                    override fun PendingSteer() { probe.calls += "pending"; slots.PendingSteer() }
                    @Composable
                    override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
                        probe.calls += "composer"; probe.composer = viewModel; probe.autoFocus = autoFocus
                        UiText("Composer autoFocus=$autoFocus")
                    }
                })
            }
        }
    }
    AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {})
}

private class AgentPageProbe {
    var pendingPanels = 0
    val calls = mutableListOf<String>()
    var history: AgentHistoryViewModel? = null
    var composer: ComposerViewModel? = null
    var input: RequestUserInputViewModel? = null
    var inputState: RequestUserInputState.Pending? = null
    var autoFocus: Boolean? = null
    var canEdit = false
}

internal fun initializedTestStorage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(
        KodexAgentSettings(
            cwd = AgentCwd("local", "."),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))),
        ),
    )

internal suspend fun pageAgent(name: String, runtime: RuntimeConfigurationViewModel, owner: CoroutineScope): PageTestAgent {
    val stored = initializedTestStorage()
    stored.commit(
        StableUserMessage(listOf(ContentItem.InputText("History $name"))),
        timestamp = Instant.fromEpochMilliseconds(1_000),
    )
    val historyScope = CoroutineScope(owner.coroutineContext + Job(owner.coroutineContext[Job]))
    val history = createAgentHistoryViewModel(
        AgentHistorySource(stored, MutableStateFlow(1)),
        historyScope, MutableStateFlow(false),
    )
    return PageTestAgent(name, runtime, history, owner)
}

internal class PageTestAgent(
    name: String,
    override val runtimeConfiguration: RuntimeConfigurationViewModel,
    historyOwner: AgentHistoryViewModel,
    owner: CoroutineScope,
) : SidebarTestAgent() {
    override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantFinal)
    override val coreSync = MutableStateFlow(AgentCoreSyncState.Ready)
    override val executionUnavailable =
        MutableStateFlow<io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason?>(null)
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    override val head = MutableStateFlow(TimelineHead(RevertClock(0), 1))
    override val timelineCommandInProgress = MutableStateFlow(false)
    override val pendingSteer = MutableStateFlow<List<AgentCommit.Steerable>>(emptyList())
    override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
    override val tokenCount = MutableStateFlow<Long?>(null)
    override val latestResponseTpsSample = MutableStateFlow<ResponseTpsSample?>(null)
    override val models = MutableStateFlow<List<ModelInfo>>(emptyList())
    override val settings = MutableStateFlow(
        KodexAgentSettings(
            cwd = AgentCwd("local", "/opaque/$name"),
            name = name,
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
        ),
    )
    val inputPorts = InputPorts().also { it.pending.value = null }
    var inputCloses = 0
    var historyCloses = 0
    override val history = object : AgentHistoryViewModel by historyOwner {
        override fun close() { historyCloses++; historyOwner.close() }
    }
    private val inputOwner = createRequestUserInputViewModel(inputPorts, owner)
    override val requestUserInput = object : RequestUserInputViewModel by inputOwner {
        override fun close() { inputCloses++; inputOwner.close() }
    }
    val submittedDrafts = mutableListOf<String>()
    val composerSubmitEnabled = MutableStateFlow(true)
    var submitReceipt: CompletableDeferred<Unit>? = null
    override val composer = createComposerViewModel(ComposerOwnerId(name), object : ComposerDependencies {
        override val submitEnabled = composerSubmitEnabled
        override val submit = ComposerSubmitPort { _, request ->
            submittedDrafts += (request.content.single() as ContentItem.InputText).text
            submitReceipt?.await()
            io.github.stream29.kodex.rpc.models.TurnControlAccepted(request.commandId)
        }
        override val failures = ComposerFailureReporter { _, _ -> error("No failure in page wiring test") }
    }, owner).also { it.update("retained $name") }

    fun closeFixture() {
        composer.close(); requestUserInput.close(); history.close()
    }
}

private fun assertPageBorrowed(agent: PageTestAgent) {
    assertEquals(0, agent.closeCount)
    assertEquals(ComposerLifecycle.Open, agent.composer.state.value.lifecycle)
    assertFalse(agent.runtimeConfiguration.state.value.closed)
    assertEquals(0, agent.inputCloses + agent.historyCloses)
}
