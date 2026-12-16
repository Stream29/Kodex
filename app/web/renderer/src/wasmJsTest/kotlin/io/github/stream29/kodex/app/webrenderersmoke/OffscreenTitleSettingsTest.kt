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
import io.github.stream29.kodex.openai.ReasoningEffortPreset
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
            scene.settle { ports.writes.size == 1 }
            assertEquals(ports.settings.value to ports.settings.value.copy(providerId = null), ports.writes.single())
            assertEquals("default-provider", ports.settings.value.providerId)
            ports.settings.value = ports.settings.value.copy(providerId = null)
            scene.settle { scene.hasDescription("Title provider: Disabled") }
            scene.clickDescription("Title model: compiled-title")
            assertFalse(scene.hasDescription("Title model: first"))
            child.setModel(OpenAiModelId("programmatic"))
            assertEquals(1, ports.writes.size)
            assertNull(ports.settings.value.providerId)
        }
    }
    test("title menus retain the stored model and custom reasoning without optimistic publication or hidden writes") {
        titleScene { ports, _, scene ->
            assertTrue(ports.writes.isEmpty())
            scene.clickDescription("Title model: compiled-title")
            scene.settle { scene.hasDescription("Title model: first") }
            scene.clickDescription("Title model: first")
            scene.settle { ports.writes.size == 1 }
            val initial = ports.settings.value
            assertEquals(initial to initial.copy(model = OpenAiModelId("first"), reasoningEffort = ReasoningEffort.Low), ports.writes.single())
            assertEquals(OpenAiModelId("compiled-title"), ports.settings.value.model)
            assertTrue(scene.hasDescription("Title model: compiled-title"))
            scene.clickDescription("Title reasoning: provider-effort")
            scene.settle { scene.hasDescription("Title reasoning: max") }
            assertTrue(scene.hasDescription("Title reasoning: low"))
            assertFalse(scene.hasDescription("Title reasoning: auto"))
            scene.clickDescription("Title reasoning: max")
            scene.settle { ports.writes.size == 2 }
            assertEquals(initial to initial.copy(reasoningEffort = ReasoningEffort.Max), ports.writes.last())
            assertEquals(initial, ports.settings.value)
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
            baseModels = listOf("first", "compiled-title").map { id ->
                ModelInfo(OpenAiModelId(id), id, ReasoningEffort.Low,
                    listOf(ReasoningEffort.Low, ReasoningEffort.Max).map { ReasoningEffortPreset(it, it.wireName) })
            },
            catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, 2),
        ),
    ))
    val writes = mutableListOf<Pair<SessionTitleSettings, SessionTitleSettings>>()
    var dismissals = 0
    override fun setSettings(expected: SessionTitleSettings, requested: SessionTitleSettings) {
        writes += expected to requested
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected title settings failure", failure) }
    override fun dismissFailure() { dismissals++ }
}
