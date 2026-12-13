package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.runtimeconfiguration.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.compose.RuntimeConfigurationFields
import io.github.stream29.kodex.app.ui.compose.rememberComposeAgentStatusRenderer
import io.github.stream29.kodex.cli.runtimeconfiguration.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenRuntimeConfigurationTest by testSuite {
    test("runtime controls wire cascade submit, rejection retry, questions mode, ACP probe retry, and close") { runtimeScene { ports, child, owner ->
        val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend busy")
        ports.modelResult = RuntimeConfigurationResult.Rejected(rejection, "Backend busy")
        val scene = OffscreenScene.create(width = 700, height = 480) {
            rememberComposeAgentStatusRenderer().Configuration(child, enabled = true)
        }
        try {
            scene.settle { scene.hasDescription("Runtime: test-model max fast") }
            scene.clickDescription("Runtime: test-model max fast")
            scene.settle { scene.focusedDescription("Runtime: Default") }
            scene.clickDescription("Runtime: Default")
            scene.settle { scene.focusedDescription("Runtime: test-model") }
            scene.clickDescription("Runtime: test-model")
            scene.settle { scene.focusedDescription("Runtime: max") }
            scene.clickDescription("Runtime: max")
            scene.settle { scene.focusedDescription("Runtime: fast") }
            assertTrue(ports.tuples.isEmpty())
            scene.escape()
            scene.settle { scene.hasDescription("Runtime: max") && !scene.hasDescription("Runtime: fast") }
            assertTrue(ports.tuples.isEmpty())
            scene.clickDescription("Runtime: max")
            scene.settle { scene.hasDescription("Runtime: default") }
            scene.clickDescription("Runtime: default")
            scene.settle { ports.reportedFailures.size == 1 && !scene.hasDescription("Runtime: default") }
            assertEquals("Backend busy", ports.reportedFailures.single().message)
            assertEquals(ServiceTier.Fast, child.state.value.responsesConfiguration?.tier)

            ports.modelResult = RuntimeConfigurationResult.Applied
            selectDefaultTier(scene)
            scene.settle { ports.tuples.size == 2 && ports.completed == 2 }
            assertEquals(1, ports.reportedFailures.size)
            assertEquals<List<Triple<OpenAiModelId, ReasoningEffort, ServiceTier>>>(
                List(2) { Triple(OpenAiModelId("test-model"), ReasoningEffort.Max, ServiceTier.Default) },
                ports.tuples,
            )

            scene.clickDescription("Questions: ask user")
            scene.settle { scene.hasDescription("Questions: no question") }
            scene.clickDescription("Questions: no question")
            scene.settle { ports.modes == listOf(RequestUserInputMode.NoQuestion) }

            val acpRunner = RuntimeRunnerConfiguration.Acp("acp-test", clientName = "Remote client", probeError = "Probe timed out")
            ports.acpClients.value = listOf(
                AcpClientConfig(
                    id = acpRunner.clientConfigId, name = "Remote provider", environmentId = "local", command = "acp-test",
                    online = true, updatedAt = Instant.fromEpochMilliseconds(0),
                ),
            )
            ports.runner.value = acpRunner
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

            child.close()
            scene.settle { !scene.hasDescription("Runtime: Remote client") }
            assertTrue(owner.coroutineContext.job.isActive)
        } finally {
            scene.close()
        }
    } }

    test("short narrow cascade scrolls focused rows and commits one exact leaf at tight font scale") { offscreenTest {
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
        val scene = OffscreenScene.create(width = 240, height = 120) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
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
            assertTrue(last.top >= 0 && last.bottom <= 120, "The focused row must scroll into the vertical viewport: $last")
            scene.key(Key.DirectionRight)
            scene.settle { scene.focusedDescription("Runtime model: Effort") }
            assertTrue(scene.hasDescription("Runtime model: Model 19"))
            scene.key(Key.DirectionRight)
            scene.settle { scene.focusedDescription("Runtime model: Tier") }
            assertTrue(scene.hasDescription("Runtime model: Model 19"))
            assertTrue(scene.hasDescription("Runtime model: Effort"))
            assertTrue(commands.isEmpty())
            scene.key(Key.Enter)
            scene.settle { commands == listOf(19) }
        } finally {
            scene.close()
        }
    } }

    test("cascade focus movement updates rendered raster and submits the focused command") { offscreenTest {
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
            RuntimeConfigurationFields(menu, enabled = true)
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
            scene.settle { commands == listOf("beta") }
        } finally {
            scene.close()
        }
    } }

    test("runtime cascade sizes short rows compactly and wraps long labels within bounded width") { offscreenTest {
        var calls = 0
        val longLabel = "a-very-long-provider-model-name-with-many-segments-".repeat(3)
        val menu = RuntimeConfigurationMenu(
            listOf(
                RuntimeMenuControlEntry(
                    "responses_model",
                    "Runtime model",
                    "short",
                    listOf(RuntimeMenuEntry.Command("short", "Short", true) { calls++ }),
                ),
                RuntimeMenuControlEntry(
                    "questions_mode",
                    "Long model",
                    "long",
                    listOf(RuntimeMenuEntry.Command("long", longLabel, false) { calls++ }),
                ),
            ),
        )
        val scene = OffscreenScene.create(width = 800, height = 240) {
            RuntimeConfigurationFields(menu, enabled = true)
        }
        try {
            scene.settle { scene.hasDescription("Runtime model: short") }
            scene.clickDescription("Runtime model: short")
            scene.settle { scene.hasDescription("Runtime model: Short") }
            val shortRow = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model: Short") == true
            }
            val shortColumn = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Runtime model menu") == true
            }
            assertTrue(shortColumn.boundsInWindow.width in 120f..150f, "Short labels should not reserve the maximum column width.")
            assertTrue(shortRow.boundsInWindow.height in 32f..40f)
            assertEquals(true, shortRow.config.getOrNull(SemanticsProperties.Selected))
            assertEquals(0, calls)
            scene.clickDescription("Runtime model: Short")
            scene.settle { calls == 1 && !scene.hasDescription("Runtime model: Short") }

            scene.clickDescription("Long model: long")
            scene.settle { scene.hasDescription("Long model: $longLabel") }
            val longColumn = scene.nodes().last {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Long model menu") == true
            }.boundsInWindow
            val longRow = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Long model: $longLabel") == true
            }.boundsInWindow
            assertTrue(longColumn.width in 200f..220f, "Long label should use bounded compact column width: $longColumn")
            assertTrue(longRow.height > 32f, "Long labels must wrap instead of being clipped to one compact row: $longRow")
        } finally {
            scene.close()
        }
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
        } finally {
            scene.close()
        }
    } }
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
    override val acpClients = MutableStateFlow<List<AcpClientConfig>>(emptyList())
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
