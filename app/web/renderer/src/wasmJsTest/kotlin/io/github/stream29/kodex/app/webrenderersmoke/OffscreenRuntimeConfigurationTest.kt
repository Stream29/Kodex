package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.input.key.Key
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.compose.RuntimeConfigurationFields
import io.github.stream29.kodex.app.ui.compose.ComposeBuiltInSessionConfigBody
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.runtimeconfiguration.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenRuntimeConfigurationTest by testSuite {
    for (panel in listOf(true, false)) {
        test("runtime rejection reports once and rendered controls stay interactive panel=$panel") { runtimeScene { ports, child, _ ->
            val failures = ports.reportedFailures
            val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend busy")
            ports.modelResult = RuntimeConfigurationResult.Rejected(rejection, "Backend busy")
            val unexpected = IllegalArgumentException("Unexpected reconfiguration failure")
            val agent = object : SidebarTestAgent() {
                override val runtimeConfiguration = child
                override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantFinal)
                override val turnState = MutableStateFlow<TurnState>(activeTestTurnState())
                override val tokenCount = MutableStateFlow<Long?>(null)
                override val settings = MutableStateFlow(
                    KodexAgentSettings(
                        cwd = AgentCwd("local", "/workspace"),
                        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                    ),
                )
                override val models = MutableStateFlow(emptyList<ModelInfo>())
            }
            var current by mutableStateOf(true)
            val scene = OffscreenScene.create(width = 480, height = 500) {
                if (current) {
                    if (panel) ComposeBuiltInSessionConfigBody(agent, null, {}, {}, onOperationFailure = { throw it }) { current }
                    else rememberComposeAgentStatusRenderer(isConfigurationCurrent = { current }).Configuration(child, enabled = true)
                }
            }
            try {
                selectDefaultTier(scene)
                scene.settle { failures.size == 1 }
                assertEquals("Backend busy", failures.single().message)
                assertEquals(ServiceTier.Fast, child.state.value.responsesConfiguration?.tier)
                assertNotEquals(TurnState.NotActive, agent.turnState.value)

                ports.modelFailure = unexpected
                selectDefaultTier(scene)
                scene.settle { failures.size == 2 }
                assertSame(unexpected, failures.last())

                ports.modelFailure = null
                ports.gate = CompletableDeferred()
                selectDefaultTier(scene)
                scene.settle { ports.tuples.size == 3 }
                current = false
                scene.settle { !scene.hasDescription("Runtime: test-model max fast") }
                ports.gate?.complete(Unit)
                scene.settle { ports.completed == 3 }
                scene.settle { failures.size == 3 }
                assertEquals("Backend busy", failures.last().message)

                current = true
                ports.modelResult = RuntimeConfigurationResult.Applied
                agent.turnState.value = TurnState.NotActive
                selectDefaultTier(scene)
                scene.settle { ports.tuples.size == 4 && ports.completed == 4 }
                assertEquals(3, failures.size)
            } finally {
                scene.close()
            }
        } }
    }

    test("draft probe failure preserves the diagnostic and offers retry through the provider menu") { runtimeScene { ports, child, _ ->
        val runner = RuntimeRunnerConfiguration.Acp("acp-test", clientName = "Remote client", probeError = "Probe timed out")
        ports.acpClients.value = listOf(
            io.github.stream29.kodex.acp.contract.AcpClientConfig(
                id = runner.clientConfigId, name = "Remote provider", environmentId = "local", command = "acp-test",
                online = true, updatedAt = Instant.fromEpochMilliseconds(0),
            ),
        )
        ports.runner.value = runner
        val scene = OffscreenScene.create(width = 700, height = 480) {
            rememberComposeAgentStatusRenderer().Configuration(child, enabled = true)
        }
        try {
            scene.settle {
                scene.hasDescription("Runtime: Remote client") && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.StateDescription) == "Probe timed out"
                }
            }
            scene.clickDescription("Runtime: Remote client")
            scene.settle { scene.hasDescription("Runtime: Remote provider") }
            scene.clickDescription("Runtime: Remote provider")
            scene.settle { scene.hasText("Retry loading options") && scene.hasText("Probe timed out") }
            scene.click("Retry loading options")
            scene.settle { ports.retriedAcpProbes == 1 }
            assertTrue(ports.acpSelections.isEmpty())
        } finally { scene.close() }
    } }

    for ((width, height) in listOf(240 to 120, 320 to 160)) {
        for (fontScale in listOf(1f, 1.5f)) {
            test("short narrow cascade scrolls focused rows and commits one exact leaf ${width}x$height font=$fontScale") { offscreenTest {
                val commands = mutableListOf<Int>()
                val models = List(20) { index ->
                    RuntimeMenuEntry.Branch(
                        "model-$index", "Model ${index.toString().padStart(2, '0')}", index == 0, "effort",
                    ) {
                        listOf(RuntimeMenuEntry.Branch("effort", "Effort", true, "tier") {
                            listOf(RuntimeMenuEntry.Command("tier", "Tier", true) { commands += index })
                        })
                    }
                }
                val menu = RuntimeConfigurationMenu(
                    listOf(
                        RuntimeMenuControlEntry("responses_model", "Runtime model", "current", models),
                        RuntimeMenuControlEntry("questions_mode", "Questions", "mode", listOf(RuntimeMenuEntry.Command("mode", "Mode", true) {})),
                    ),
                )
                val scene = OffscreenScene.create(width = width, height = height) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        RuntimeConfigurationFields(menu, enabled = true)
                    }
                }
                try {
                    scene.settle { scene.hasDescription("Runtime model: current") }
                    scene.clickDescription("Runtime model: current")
                    scene.settle { scene.focusedDescription("Runtime model: Model 00") }
                    scene.key(Key.MoveEnd)
                    scene.settle { scene.focusedDescription("Runtime model: Model 19") }
                    val last = scene.nodes().first {
                        it.config.getOrNull(SemanticsProperties.Focused) == true &&
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model: Model 19") == true
                    }.boundsInWindow
                    assertTrue(last.top >= 0 && last.bottom <= height, "The focused row must scroll into the vertical viewport: $last")
                    scene.key(Key.DirectionRight)
                    scene.settle { scene.focusedDescription("Runtime model: Effort") }
                    assertTrue(scene.hasDescription("Runtime model: Model 19"))
                    scene.key(Key.DirectionRight)
                    scene.settle { scene.focusedDescription("Runtime model: Tier") }
                    assertTrue(scene.hasDescription("Runtime model: Model 19"))
                    assertTrue(scene.hasDescription("Runtime model: Effort"))
                    assertTrue(commands.isEmpty())
                    scene.key(Key.Enter)
                    scene.settle { commands.size == 1 }
                    assertEquals(listOf(19), commands)
                } finally { scene.close() }
            } }
        }
    }
    for (dark in listOf(false, true)) {
        for (fontScale in listOf(1f, 1.5f)) {
            test("cascade focus is visible and submits the focused command dark=$dark font=$fontScale") { offscreenTest {
                val commands = mutableListOf<String>()
                val menu = RuntimeConfigurationMenu(
                    listOf(
                        RuntimeMenuControlEntry(
                            "responses_model",
                            "Runtime model",
                            "current",
                            listOf(
                                RuntimeMenuEntry.Command("alpha", "Alpha", true) { commands += "alpha" },
                                RuntimeMenuEntry.Command("beta", "Beta", false) { commands += "beta" },
                            ),
                        ),
                        RuntimeMenuControlEntry(
                            "questions_mode",
                            "Questions",
                            "mode",
                            listOf(RuntimeMenuEntry.Command("mode", "Mode", true) { commands += "mode" }),
                        ),
                    ),
                )
                val scene = OffscreenScene.create(width = 480, height = 240) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                            RuntimeConfigurationFields(menu, enabled = true)
                        }
                    }
                }
                try {
                    scene.settle { scene.hasDescription("Runtime model: current") }
                    scene.clickDescription("Runtime model: current")
                    scene.settle { scene.focusedDescription("Runtime model: Alpha") }
                    repeat(30) { scene.advance() }
                    val first = scene.frame()
                    assertTrue(first.contentEquals(scene.frame()), "The first focused raster must be stable.")
                    scene.key(Key.DirectionDown)
                    scene.settle { scene.focusedDescription("Runtime model: Beta") }
                    val options = scene.nodes().filter { it.config.contains(SemanticsProperties.Selected) }
                    assertTrue(options.any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model: Alpha") == true &&
                            it.config.getOrNull(SemanticsProperties.Selected) == true
                    }, "The selected option stays selected while focus moves")
                    repeat(30) { scene.advance() }
                    val second = scene.frame()
                    assertTrue(second.contentEquals(scene.frame()), "The second focused raster must be stable.")
                    assertFalse(first.contentEquals(second), "Moving focus must change the visible cascade raster.")
                    assertTrue(commands.isEmpty())
                    scene.key(Key.Enter)
                    scene.settle { commands.size == 1 }
                    assertEquals(listOf("beta"), commands)
                } finally { scene.close() }
            } }
        }
    }
    test("runtime cascade uses compact rows and preserves readable long labels") { runtimeScene { ports, child, _ ->
        val longLabel = "a-very-long-provider-model-name-with-many-segments-".repeat(3)
        ports.setModels(listOf(ModelInfo(
            OpenAiModelId(longLabel), "Long model",
            supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Low, "Low")),
        )))
        val scene = OffscreenScene.create(width = 800, height = 240) {
            RuntimeConfigurationMenuContent(child, onOperationFailure = { throw it }) { RuntimeConfigurationFields(it) }
        }
        try {
            val trigger = "Runtime: test-model max fast"
            scene.settle { scene.hasDescription(trigger) }
            scene.clickDescription(trigger)
            scene.settle { scene.hasDescription("Runtime: Default") }
            scene.clickDescription("Runtime: Default")
            scene.settle { scene.hasDescription("Runtime: first-model") || scene.hasDescription("Runtime: $longLabel") }
            val menu = scene.nodes().last {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime menu") == true
            }.boundsInWindow
            val row = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime: $longLabel") == true
            }.boundsInWindow
            assertTrue(menu.width in 120f..220f, "Compact column must not stay at the original 240dp.")
            assertTrue(menu.width >= 200f, "A long label should use the available bounded column width.")
            assertTrue(row.height >= 32f, "A long wrapped label must remain an accessible target.")
            assertTrue(row.height > 32f, "Long labels must wrap instead of being clipped to one compact row.")
            scene.frame()
        } finally { scene.close() }
    } }
    test("runtime cascade keeps short rows compact with exact semantics") { offscreenTest {
        var calls = 0
        val menu = RuntimeConfigurationMenu(
            listOf(
                RuntimeMenuControlEntry("responses_model", "Runtime model", "short", listOf(RuntimeMenuEntry.Command("short", "Short", true) { calls++ })),
                RuntimeMenuControlEntry("questions_mode", "Questions", "mode", listOf(RuntimeMenuEntry.Command("mode", "Mode", true) { calls++ })),
            ),
        )
        val scene = OffscreenScene.create(width = 500, height = 240) {
            RuntimeConfigurationFields(menu, enabled = true)
        }
        try {
            scene.settle { scene.hasDescription("Runtime model: short") }
            scene.clickDescription("Runtime model: short")
            scene.settle { scene.hasDescription("Runtime model: Short") }
            val row = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model: Short") == true
            }
            val column = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model menu") == true
            }
            assertTrue(column.boundsInWindow.width in 120f..150f, "Short labels should not reserve the maximum column width.")
            assertTrue(row.boundsInWindow.height in 32f..40f)
            assertEquals(true, row.config.getOrNull(SemanticsProperties.Selected))
            assertEquals(0, calls)
            scene.clickDescription("Runtime model: Short")
            scene.settle { calls == 1 }
        } finally { scene.close() }
    } }
    test("both runtime triggers preserve measured focus and keyboard menu return") { runtimeScene { ports, child, _ ->
        val scene = OffscreenScene.create(width = 500, height = 240) {
            RuntimeConfigurationMenuContent(child, onOperationFailure = { throw it }) { RuntimeConfigurationFields(it) }
        }
        try {
            val model = "Runtime: test-model max fast"
            val questions = "Questions: ask user"
            scene.settle { scene.hasDescription(model) && scene.hasDescription(questions) }
            for (description in listOf(model, questions)) {
                val trigger = scene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
                }
                assertTrue(trigger.boundsInWindow.width >= 32f)
                assertTrue(trigger.boundsInWindow.height >= 32f)
                scene.clickDescription(description)
                scene.settle { scene.hasDescription(if (description == model) "Runtime: Default" else "Questions: no question") }
                scene.escape()
                scene.settle { scene.focusedDescription(description) }
                scene.key(Key.Enter)
                scene.settle { scene.hasDescription(if (description == model) "Runtime: Default" else "Questions: no question") }
                scene.escape()
                scene.settle { scene.focusedDescription(description) }
            }
            assertTrue(ports.tuples.isEmpty())
            assertTrue(ports.modes.isEmpty())
        } finally { scene.close() }
    } }
    test("runtime navigation keeps selected focus and writes one tuple only at tier leaf") { runtimeScene { ports, child, owner ->
        val scene = OffscreenScene.create {
            RuntimeConfigurationMenuContent(child, onOperationFailure = { throw it }) { RuntimeConfigurationFields(it) }
        }
        try {
            scene.settle { scene.hasDescription("Runtime: test-model max fast") }
            scene.clickDescription("Runtime: test-model max fast")
            scene.settle { scene.focusedDescription("Runtime: Default") }
            scene.clickDescription("Runtime: Default")
            scene.settle { scene.focusedDescription("Runtime: test-model") }
            scene.clickDescription("Runtime: test-model")
            scene.settle { scene.focusedDescription("Runtime: max") }
            assertTrue(scene.hasDescription("Runtime: test-model"))
            scene.clickDescription("Runtime: max")
            scene.settle { scene.focusedDescription("Runtime: fast") }
            assertTrue(scene.hasDescription("Runtime: test-model"))
            assertTrue(scene.hasDescription("Runtime: max"))
            assertTrue(ports.tuples.isEmpty())
            scene.escape()
            scene.settle { scene.hasDescription("Runtime: max") && !scene.hasDescription("Runtime: fast") }
            assertTrue(ports.tuples.isEmpty())
            scene.clickDescription("Runtime: max")
            scene.settle { scene.hasDescription("Runtime: default") }
            scene.clickDescription("Runtime: default")
            scene.settle { ports.tuples.size == 1 }
            assertEquals<List<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>>(
                listOf(Triple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Default)), ports.tuples,
            )
            assertEquals(ServiceTier.Fast, ports.responsesRunner.tier)
            assertTrue(
                scene.nodes().flatMap {
                    it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }.any { it.startsWith("Runtime: test-model max fast") },
            )
            scene.clickDescription("Questions: ask user")
            scene.settle { scene.hasDescription("Questions: no question") }
            scene.clickDescription("Questions: no question")
            scene.settle { ports.modes.size == 1 }
            assertEquals(listOf(RequestUserInputMode.NoQuestion), ports.modes)
            assertEquals(RequestUserInputMode.AskUser, ports.responsesRunner.requestUserInputMode)
            assertTrue(owner.coroutineContext.job.isActive)
            scene.frame()
        } finally { scene.close() }
        assertFalse(child.state.value.closed)
    } }
    test("missing metadata displays custom saved effort and tier without automatic correction") { runtimeScene { ports, child, _ ->
        ports.runner.value = RuntimeRunnerConfiguration.Responses(
            providerId = "default-provider",
            model = OpenAiModelId("missing"),
            reasoning = ReasoningEffort.Custom("provider-effort"),
            tier = ServiceTier.Flex,
            requestUserInputMode = RequestUserInputMode.AskUser,
        )
        ports.setModels(listOf(ModelInfo(OpenAiModelId("other"), "Other")))
        val scene = OffscreenScene.create {
            RuntimeConfigurationMenuContent(child, onOperationFailure = { throw it }) { RuntimeConfigurationFields(it) }
        }
        try {
            scene.settle { scene.hasDescription("Runtime: missing provider-effort flex") }
            assertTrue(ports.tuples.isEmpty())
            scene.clickDescription("Runtime: missing provider-effort flex")
            scene.settle { scene.hasDescription("Runtime: Default") }
            scene.clickDescription("Runtime: Default")
            scene.settle { scene.hasDescription("Runtime: missing") }
            scene.clickDescription("Runtime: missing")
            scene.settle { scene.hasDescription("Runtime: provider-effort") }
            scene.clickDescription("Runtime: provider-effort")
            scene.settle { scene.hasDescription("Runtime: default") }
            assertFalse(scene.hasDescription("Runtime: flex"))
            scene.clickDescription("Runtime: default")
            scene.settle { ports.tuples.size == 1 }
            assertEquals<List<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>>(
                listOf(Triple(OpenAiModelId("missing"), ReasoningEffort.Custom("provider-effort"), ServiceTier.Default)), ports.tuples,
            )
            assertEquals(ServiceTier.Flex, ports.responsesRunner.tier)
        } finally { scene.close() }
    } }
    for (replace in listOf(false, true)) {
        test("accepted runtime command survives removing or replacing its renderer replace=$replace") { runtimeScene { ports, child, owner ->
            ports.gate = CompletableDeferred()
            val replacementPorts = RuntimePorts()
            val replacement = createRuntimeConfigurationViewModel(replacementPorts, owner)
            val selected = MutableStateFlow(child)
            val scene = OffscreenScene.create {
                RuntimeConfigurationMenuContent(selected.collectAsState().value, onOperationFailure = { throw it }) {
                    RuntimeConfigurationFields(it)
                }
            }
            var sceneClosed = false
            try {
                scene.settle { scene.hasDescription("Runtime: test-model max fast") }
                scene.clickDescription("Runtime: test-model max fast")
                scene.settle { scene.hasDescription("Runtime: Default") }
                scene.clickDescription("Runtime: Default")
                scene.settle { scene.hasDescription("Runtime: test-model") }
                scene.clickDescription("Runtime: test-model")
                scene.settle { scene.hasDescription("Runtime: max") }
                scene.clickDescription("Runtime: max")
                scene.settle { scene.hasDescription("Runtime: default") }
                scene.clickDescription("Runtime: default")
                scene.settle { ports.tuples.size == 1 }
                if (replace) {
                    selected.value = replacement
                    scene.settle { scene.hasDescription("Runtime: test-model max fast") }
                } else {
                    scene.close()
                    sceneClosed = true
                }
                ports.gate?.complete(Unit)
                withTimeout(5_000) { while (ports.completed == 0) delay(1) }
                assertEquals(0, ports.cancelled)
                assertEquals(1, ports.completed)
                assertFalse(child.state.value.closed)
                assertFalse(replacement.state.value.closed)
                assertTrue(replacementPorts.tuples.isEmpty())
            } finally {
                if (!sceneClosed) scene.close()
                replacement.close()
            }
        } }
    }
    test("runtime menu builds only opened descendants and leaf captures the displayed tuple") {
        var effortReads = 0
        var tierReads = 0
        val efforts = object : AbstractList<ReasoningEffort>() {
            private val values = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.Max)
            override val size = values.size
            override fun get(index: Int): ReasoningEffort { effortReads++; return values[index] }
        }
        val tiers = object : AbstractList<ServiceTier>() {
            override val size = ServiceTier.entries.size
            override fun get(index: Int): ServiceTier { tierReads++; return ServiceTier.entries[index] }
        }
        val runner = RuntimeRunnerConfiguration.Responses(
            providerId = "default",
            model = OpenAiModelId("model0"),
            reasoning = ReasoningEffort.Max,
            tier = ServiceTier.Fast,
            requestUserInputMode = RequestUserInputMode.AskUser,
        )
        val models = List(1_000) {
            RuntimeConfigurationModelOption(OpenAiModelId("model$it"), efforts, tiers)
        }
        val state = RuntimeConfigurationState(
            runner = runner,
            providerOptions = listOf(RuntimeConfigurationProviderOption("default", "Default", ProviderProtocol.CodexApi, models)),
            modelOptions = models,
        )
        val tuples = mutableListOf<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>()
        val menu = assertNotNull(runtimeConfigurationMenu(state) { selection ->
            if (selection is RuntimeMenuSelection.ResponsesModel) {
                tuples += Triple(selection.model, selection.effort, selection.tier)
            }
        })
        val providerRoots = menu.controls.first { it.id == RuntimeMenuControl.ProviderModelId }.roots
        val modelRoots = (providerRoots.single() as RuntimeMenuEntry.Branch).children()
        assertEquals(1_000, modelRoots.size)
        assertTrue(effortReads < 1_010)
        assertEquals(0, tierReads)
        val effortMenu = (modelRoots.last() as RuntimeMenuEntry.Branch).children()
        assertEquals(4, effortMenu.size)
        val tierReadsBeforeOpen = tierReads
        assertTrue(tierReadsBeforeOpen <= effortMenu.size)
        val tierMenu = (effortMenu.first() as RuntimeMenuEntry.Branch).children()
        assertEquals(tierReadsBeforeOpen + ServiceTier.entries.size, tierReads)
        assertTrue(tuples.isEmpty())
        (tierMenu.last() as RuntimeMenuEntry.Command).onSelect()
        assertEquals<List<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>>(
            listOf(Triple(OpenAiModelId("model999"), ReasoningEffort.Low, ServiceTier.Ultrafast)), tuples,
        )
        assertNull(runtimeConfigurationMenu(state.copy(closed = true)) { error("closed") })
    }
}

private fun OffscreenScene.focusedDescription(description: String): Boolean = nodes().any {
    it.config.getOrNull(SemanticsProperties.Focused) == true &&
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
}

private suspend fun selectDefaultTier(scene: OffscreenScene) {
    val triggerPrefix = "Runtime: test-model max fast"
    scene.settle {
        scene.nodes().flatMap {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }.any { it.startsWith(triggerPrefix) }
    }
    val triggerDescription = scene.nodes().flatMap {
        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }.first { it.startsWith(triggerPrefix) }
    scene.clickDescription(triggerDescription)
    val path = listOf("Default", "test-model", "max", "default")
    for (label in path) {
        val description = "Runtime: $label"
        scene.settle { scene.hasDescription(description) }
        scene.clickDescription(description)
    }
}

internal suspend fun runtimeScene(
    block: suspend (RuntimePorts, RuntimeConfigurationViewModel, CoroutineScope) -> Unit,
) = offscreenTest {
    val ports = RuntimePorts()
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createRuntimeConfigurationViewModel(ports, owner) { ports.reportedFailures += it }
    try { block(ports, child, owner) } finally { child.close(); owner.coroutineContext.job.cancelAndJoin() }
}

internal class RuntimePorts : RuntimeConfigurationDependencies {
    val reportedFailures = mutableListOf<Throwable>()
    override val runner = MutableStateFlow<RuntimeRunnerConfiguration>(
        RuntimeRunnerConfiguration.Responses(
            providerId = "default-provider",
            model = OpenAiModelId("test-model"),
            reasoning = ReasoningEffort.Max,
            tier = ServiceTier.Fast,
            requestUserInputMode = RequestUserInputMode.AskUser,
        ),
    )
    val responsesRunner: RuntimeRunnerConfiguration.Responses
        get() = runner.value as RuntimeRunnerConfiguration.Responses
    private val defaultProvider = ProviderSummary(
        id = "default-provider",
        label = "Default",
        protocol = ProviderProtocol.ChatGptOAuth,
        capabilities = setOf(ProviderCapability.Llm),
        compactionStrategy = ProviderCompactionStrategy.RemoteV2,
        updatedAt = Instant.fromEpochMilliseconds(0),
    )
    override val providerCatalog = MutableStateFlow(
        listOf(
            ProviderCatalogEntry(
                provider = defaultProvider,
                baseModels = listOf(
                    ModelInfo(OpenAiModelId("first-model"), "First", supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Low, "Low"))),
                    ModelInfo(
                        OpenAiModelId("test-model"), "Test",
                        supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Low, "Low"), ReasoningEffortPreset(ReasoningEffort.Max, "Max")),
                        serviceTiers = listOf(ModelServiceTier(ServiceTier.Fast.requestValue, "Fast", "Fast")),
                    ),
                ),
                catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, 2),
            ),
        ),
    )
    fun setModels(models: List<ModelInfo>) {
        providerCatalog.value = listOf(
            ProviderCatalogEntry(
                provider = defaultProvider,
                baseModels = models,
                catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, models.size),
            ),
        )
    }
    override val effectiveEnvironmentId = MutableStateFlow("local")
    override val acpClients = MutableStateFlow<List<io.github.stream29.kodex.acp.contract.AcpClientConfig>>(emptyList())
    val tuples = mutableListOf<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>()
    val modes = mutableListOf<RequestUserInputMode>()
    val acpOptions = mutableListOf<Pair<String, String>>()
    val acpSelections = mutableListOf<Pair<String, Map<String, String>>>()
    var retriedAcpProbes = 0
    override fun retryAcpProbe() { retriedAcpProbes++ }
    var gate: CompletableDeferred<Unit>? = null
    var modelResult: RuntimeConfigurationResult = RuntimeConfigurationResult.Applied
    var modelFailure: Throwable? = null
    var cancelled = 0
    var completed = 0
    override suspend fun updateModelConfiguration(
        providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier,
    ): RuntimeConfigurationResult {
        tuples += Triple(model, effort, tier)
        try { gate?.await(); completed++ } catch (failure: CancellationException) { cancelled++; throw failure }
        modelFailure?.let { throw it }
        return modelResult
    }
    override suspend fun selectAcpConfiguration(
        clientConfigId: String, configOverrides: Map<String, String>,
    ): RuntimeConfigurationResult {
        acpSelections += clientConfigId to configOverrides
        configOverrides.forEach { (k, v) -> acpOptions += k to v }
        return RuntimeConfigurationResult.Applied
    }
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) { modes += mode }
    override suspend fun updateAcpConfigOption(configId: String, value: String) { acpOptions += configId to value }
}
