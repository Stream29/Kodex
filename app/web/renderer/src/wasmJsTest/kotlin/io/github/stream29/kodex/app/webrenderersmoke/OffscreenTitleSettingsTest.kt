package io.github.stream29.kodex.app.webrenderersmoke

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.sessiontitlesettings.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettingsContent
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenTitleSettingsTest by testSuite {
    test("Disabled provider selection waits for source and disables the other menus") {
        titleScene { ports, child, scene ->
            scene.clickDescription("Title provider: Default")
            scene.settle { scene.hasDescription("Title provider: Disabled") }
            scene.clickDescription("Title provider: Disabled")
            scene.settle { ports.providerWrites.size == 1 }
            assertEquals(listOf<Pair<String?, String?>>("default-provider" to null), ports.providerWrites)
            assertEquals("default-provider", ports.settings.value.providerId)
            ports.settings.value = ports.settings.value.copy(providerId = null)
            scene.settle { scene.hasDescription("Title provider: Disabled") }
            scene.clickDescription("Title model: compiled-title")
            assertFalse(scene.hasDescription("Title model: first"))
            assertTrue(ports.modelWrites.isEmpty())
            child.setModel(OpenAiModelId("programmatic"))
            assertEquals(listOf(OpenAiModelId("compiled-title") to OpenAiModelId("programmatic")), ports.modelWrites)
            assertNull(ports.settings.value.providerId)
        }
    }
    test("title menus retain the stored model and custom reasoning without optimistic publication or hidden writes") {
        titleScene { ports, _, scene ->
            assertTrue(ports.providerWrites.isEmpty() && ports.modelWrites.isEmpty() && ports.reasoningWrites.isEmpty())
            scene.clickDescription("Title model: compiled-title")
            scene.settle { scene.hasDescription("Title model: first") }
            scene.clickDescription("Title model: first")
            scene.settle { ports.modelWrites.size == 1 }
            assertEquals(listOf(OpenAiModelId("compiled-title") to OpenAiModelId("first")), ports.modelWrites)
            assertEquals(OpenAiModelId("compiled-title"), ports.settings.value.model)
            assertTrue(scene.hasDescription("Title model: compiled-title"))
            scene.clickDescription("Title reasoning: provider-effort")
            scene.settle { scene.hasDescription("Title reasoning: max") }
            for (effort in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")) {
                assertTrue(scene.hasDescription("Title reasoning: $effort"))
            }
            scene.clickDescription("Title reasoning: max")
            scene.settle { ports.reasoningWrites.size == 1 }
            assertEquals<List<Pair<ReasoningEffort, ReasoningEffort>>>(
                listOf(ReasoningEffort.Custom("provider-effort") to ReasoningEffort.Max), ports.reasoningWrites,
            )
            assertIs<ReasoningEffort.Custom>(ports.settings.value.reasoningEffort)
            assertEquals(1, ports.modelWrites.size)
            assertEquals(1, ports.reasoningWrites.size)
            scene.frame()
        }
    }
}

private suspend fun titleScene(block: suspend (TitlePorts, SessionTitleSettingsViewModel, OffscreenScene) -> Unit) = offscreenTest {
    val ports = TitlePorts()
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createSessionTitleSettingsViewModel(ports, owner)
    var output: OffscreenScene? = null
    try {
        val scene = OffscreenScene.create {
            SessionTitleSettingsContent(child, rememberComposeSettingsRenderer())
        }.also { output = it }
        scene.settle { scene.hasDescription("Title model: compiled-title") }
        block(ports, child, scene)
        scene.close()
        output = null
        assertFalse(child.state.value.closed)
    } finally {
        output?.close()
        child.close()
        owner.coroutineContext.job.cancelAndJoin()
    }
}

internal class TitlePorts : SessionTitleSettingsDependencies {
    override val settings = MutableStateFlow(
        SessionTitleSettings(
            providerId = "default-provider", model = OpenAiModelId("compiled-title"),
            reasoningEffort = ReasoningEffort.Custom("provider-effort"),
        ),
    )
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
            baseModels = listOf(ModelInfo(OpenAiModelId("first"), "First")),
            catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, 1),
        ),
    ))
    val providerWrites = mutableListOf<Pair<String?, String?>>()
    val modelWrites = mutableListOf<Pair<OpenAiModelId, OpenAiModelId>>()
    val reasoningWrites = mutableListOf<Pair<ReasoningEffort, ReasoningEffort>>()
    var dismissals = 0
    override fun setProviderId(expected: String?, providerId: String?) {
        providerWrites += expected to providerId
    }
    override fun setModel(expected: OpenAiModelId, model: OpenAiModelId) {
        modelWrites += expected to model
    }
    override fun setReasoningEffort(expected: ReasoningEffort, reasoningEffort: ReasoningEffort) {
        reasoningWrites += expected to reasoningEffort
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected title settings failure", failure) }
    override fun dismissFailure() { dismissals++ }
}
