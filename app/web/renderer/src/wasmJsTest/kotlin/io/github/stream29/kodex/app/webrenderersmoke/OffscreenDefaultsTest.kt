package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import androidx.compose.runtime.Composable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.createNewSessionDefaultsViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.newsessiondefaults.DefaultsChoiceField
import io.github.stream29.kodex.cli.newsessiondefaults.NewSessionDefaultsContent
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenDefaultsTest by testSuite {
    test("four defaults menus preserve canonical choices and typed baselines without optimistic state") { defaultsScene { ports, child ->
        val scene = OffscreenScene.create { NewSessionDefaultsContent(child, rememberComposeSettingsRenderer()) }
        try {
            scene.settle { scene.hasDescription("Model: orphan") }
            val labels = listOf("Model", "Reasoning", "Service tier", "Questions")
            assertEquals(labels, labels.sortedBy { scene.text(it).boundsInWindow.top })
            scene.clickDescription("Model: orphan")
            scene.settle { scene.hasDescription("Model: catalog-b") }
            assertTrue(scene.hasDescription("Model: catalog-a"))
            scene.clickDescription("Model: catalog-b")
            scene.settle { ports.admissions.size == 1 }
            scene.clickDescription("Reasoning: medium")
            scene.settle { scene.hasDescription("Reasoning: max") }
            for (effort in listOf("medium", "max")) {
                assertTrue(scene.hasDescription("Reasoning: $effort"))
            }
            assertFalse(scene.hasDescription("Reasoning: auto"))
            scene.clickDescription("Reasoning: max")
            scene.settle { ports.admissions.size == 2 }
            scene.clickDescription("Service tier: default")
            scene.settle { scene.hasDescription("Service tier: ultrafast") }
            for (tier in listOf("default", "fast", "flex", "ultrafast")) assertTrue(scene.hasDescription("Service tier: $tier"))
            scene.clickDescription("Service tier: ultrafast")
            scene.settle { ports.admissions.size == 3 }
            scene.clickDescription("Questions: ask user")
            scene.settle { scene.hasDescription("Questions: no question") }
            scene.clickDescription("Questions: no question")
            scene.settle { ports.admissions.size == 4 }
            val initial = ports.defaults.value
            val responses = initial.providerConfig as AgentProviderSelection.Responses
            assertEquals(listOf(
                initial.copy(providerConfig = responses.copy(model = OpenAiModelId("catalog-b"))),
                initial.copy(providerConfig = responses.copy(reasoningEffort = ReasoningEffort.Max)),
                initial.copy(providerConfig = responses.copy(serviceTier = ServiceTier.Ultrafast)),
                initial.copy(requestUserInputMode = RequestUserInputMode.NoQuestion),
            ), ports.admissions)
            assertEquals(0L, child.state.value.revision)
            assertEquals("orphan", (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).model.value)
            assertTrue(scene.hasDescription("Model: orphan"))
            assertFalse(scene.hasText("Working directory"))
            scene.frame()
        } finally { scene.close() }
        assertTrue(child.state.value.active)
    } }
    test("captured defaults callback submits displayed revision and stale selection does not become latest write") { defaultsScene { ports, child ->
        val selections = mutableMapOf<String, (String) -> Unit>()
        val scene = OffscreenScene.create {
            val graphical = rememberComposeSettingsRenderer()
            val recording = object : SettingsRenderer by graphical {
                @Composable
                override fun Choice(
                    fieldKey: String, label: String, options: List<UiChoiceOption>, selectedKey: String,
                    onSelect: (String) -> Unit, enabled: Boolean, supportingText: String?,
                ) {
                    selections[fieldKey] = onSelect
                    graphical.Choice(fieldKey, label, options, selectedKey, onSelect, enabled, supportingText)
                }
            }
            NewSessionDefaultsContent(child, recording)
        }
        try {
            scene.settle { scene.hasDescription("Model: orphan") }
            val stale = assertNotNull(selections[DefaultsChoiceField.Model.name])
            ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("updated")))
            scene.settle { scene.hasDescription("Model: updated") }
            assertEquals(1L, child.state.value.revision)
            stale("catalog-b")
            assertTrue(ports.admissions.isEmpty())
            selections.getValue(DefaultsChoiceField.Model.name)("catalog-b")
            val selected = ports.admissions.single().providerConfig as AgentProviderSelection.Responses
            assertEquals(OpenAiModelId("catalog-b"), selected.model)
        } finally { scene.close() }
    } }
    test("closed defaults keep passive display but all controls are disabled") { defaultsScene { ports, child ->
        val scene = OffscreenScene.create { NewSessionDefaultsContent(child, rememberComposeSettingsRenderer()) }
        try {
            scene.settle { scene.hasDescription("Model: orphan") }
            child.close()
            scene.settle { !child.state.value.active }
            scene.clickDescription("Model: orphan")
            assertFalse(scene.hasDescription("Model: catalog-b"))
            assertTrue(ports.admissions.isEmpty())
            assertTrue(scene.hasText("Model behavior"))
        } finally { scene.close() }
    } }
    test("a staged change away from ACP can select Automatic provider") { defaultsScene { ports, child ->
        ports.defaults.value = KodexNewSessionSettings(
            providerConfig = AgentProviderConfig.Acp("acp-start"),
            defaultEnvironmentId = "acp-environment",
        )
        val scene = OffscreenScene.create { NewSessionDefaultsContent(child, rememberComposeSettingsRenderer()) }
        try {
            scene.settle { scene.hasDescription("Default environment: Unavailable (acp-environment)") }
            scene.clickDescription("Default environment: Unavailable (acp-environment)")
            scene.settle { scene.hasDescription("Default environment: Automatic") }
            scene.clickDescription("Default environment: Automatic")
            scene.settle { scene.hasDescription("Provider: Select provider") }
            scene.clickDescription("Provider: Select provider")
            scene.settle { scene.hasDescription("Provider: Automatic provider") }
            scene.clickDescription("Provider: Automatic provider")
            scene.settle { child.state.value.settings.providerConfig is AgentProviderSelection.Responses }
            assertNull((ports.defaults.value.providerConfig as AgentProviderSelection.Responses).providerId)
            assertNull(ports.defaults.value.defaultEnvironmentId)
            assertNull(child.state.value.pendingEnvironment)
        } finally { scene.close() }
    } }
}

private suspend fun defaultsScene(block: suspend (DefaultsPorts, NewSessionSettingsViewModel) -> Unit) = offscreenTest {
    val ports = DefaultsPorts()
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createNewSessionDefaultsViewModel(ports, owner)
    try { block(ports, child) } finally { child.close(); owner.coroutineContext.job.cancelAndJoin() }
}

internal class DefaultsPorts : NewSessionDefaultsDependencies {
    override val defaults = MutableStateFlow(KodexNewSessionSettings(
        providerConfig = AgentProviderSelection.Responses(
            model = OpenAiModelId("orphan"),
            reasoningEffort = ReasoningEffort.Medium,
        ),
    ))
    override val providerCatalogs = MutableStateFlow(listOf(
        ProviderCatalogEntry(
            provider = ProviderSummary(
                id = "default-provider",
                label = "Default",
                protocol = ProviderProtocol.ChatGptOAuth,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.RemoteV2,
                updatedAt = Instant.fromEpochMilliseconds(0),
            ),
            baseModels = listOf("catalog-a", "catalog-b", "orphan").map { id ->
                ModelInfo(OpenAiModelId(id), id, ReasoningEffort.Medium,
                    listOf(ReasoningEffort.Medium, ReasoningEffort.Max).map { ReasoningEffortPreset(it, it.wireName) },
                    listOf(ServiceTier.Fast, ServiceTier.Flex, ServiceTier.Ultrafast).map { ModelServiceTier(it.requestValue, "", "") })
            },
            catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, 3),
        ),
    ))
    val admissions = mutableListOf<KodexNewSessionSettings>()
    override fun admitExecutionDefaults(
        expected: KodexNewSessionSettings, environmentId: String?, providerConfig: AgentProviderSelection,
    ) {
        assertEquals(expected, defaults.value)
        val next = expected.copy(defaultEnvironmentId = environmentId, providerConfig = providerConfig)
        admissions += next
        if (expected.providerConfig is AgentProviderConfig.Acp) defaults.value = next
    }
    override fun admitRequestUserInputMode(expected: RequestUserInputMode, requested: RequestUserInputMode) {
        assertEquals(defaults.value.requestUserInputMode, expected)
        admissions += defaults.value.copy(requestUserInputMode = requested)
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected command failure", failure) }
    override fun dismissFailure() = Unit
}
