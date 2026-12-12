package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.LocalDensity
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
    test("during a turn the composer keeps Send and the header owns Stop") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("send", runtime, owner)
        agent.turnState.value = activeTestTurnState(TurnPhase.Compacting)
        agent.composer.update(" \t ")
        val scene = OffscreenScene.create {
            val renderer = rememberComposeAgentPageRenderer(remember { ComposeHistoryViewState() }, agent = agent)
            WithUiRenderer(OffscreenComposerEditorRenderer) {
                AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {})
            }
        }
        fun send(): SemanticsNode? = scene.nodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                sequenceOf(node).plus(node.children.asSequence()).any { candidate ->
                    candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Send" } == true
                }
        }
        try {
            scene.settle { scene.hasText("Send") && scene.hasText("Stop") }
            assertTrue(SemanticsProperties.Disabled in assertNotNull(send()).config)
            agent.composer.update("steer")
            scene.settle { send()?.config?.let { SemanticsProperties.Disabled !in it } == true }
            val staleClick = assertNotNull(send()?.config?.getOrNull(SemanticsActions.OnClick)?.action)
            agent.composer.update(" ")
            staleClick()
            assertTrue(agent.submittedDrafts.isEmpty())
            agent.composer.update("steer")
            scene.settle { send()?.config?.let { SemanticsProperties.Disabled !in it } == true }
            scene.click("Send")
            scene.settle { agent.composer.state.value.text.isEmpty() }
            assertEquals(listOf("steer"), agent.submittedDrafts)
            agent.composer.update("hold")
            agent.coreSync.value = AgentCoreSyncState.Reconnecting
            scene.settle { send()?.config?.let { SemanticsProperties.Disabled in it } == true }
        } finally {
            try { scene.close() } finally { agent.closeFixture() }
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

private object OffscreenComposerEditorRenderer : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean,
        readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int,
        submitKey: SubmitKey, revision: Long?,
    ) {
        androidx.compose.material3.Text(text)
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
                    override fun History(viewModel: AgentHistoryViewModel, shellSessions: AgentShellSessionRegistry, canEdit: Boolean) {
                        probe.calls += "history"; probe.history = viewModel; probe.canEdit = canEdit
                        slots.History(viewModel, shellSessions, canEdit)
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
    override val composer = createComposerViewModel(ComposerOwnerId(name), object : ComposerDependencies {
        override val submit = ComposerSubmitPort { _, request ->
            submittedDrafts += (request.content.single() as ContentItem.InputText).text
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
