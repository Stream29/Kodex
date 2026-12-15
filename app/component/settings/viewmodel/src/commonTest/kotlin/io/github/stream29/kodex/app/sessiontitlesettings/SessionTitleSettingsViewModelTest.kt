@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.sessiontitlesettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val sessionTitleSettingsViewModelTest by testSuite {
    test("disabled and withdrawn bindings keep saved values for display only") {
        runTest {
            val deps = TitlePorts()
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            assertEquals(DefaultSessionTitleModel, vm.state.value.effectiveModel)
            assertTrue(vm.state.value.modelOptions.isEmpty())
            assertTrue(vm.state.value.reasoningOptions.isEmpty())
            vm.setModel(OpenAiModelId("first"))
            vm.setReasoningEffort(ReasoningEffort.Max)
            deps.settings.value = SessionTitleSettings("p-1", OpenAiModelId("withdrawn"), ReasoningEffort.Custom("legacy"))
            runCurrent()
            assertEquals(listOf("first", "new"), vm.state.value.modelOptions.map { it.value })
            assertTrue(vm.state.value.reasoningOptions.isEmpty())
            assertEquals("legacy", vm.state.value.reasoningEffort.wireName)
            deps.providerCatalogs.value = emptyList()
            runCurrent()
            assertTrue(vm.state.value.selectedProviderUnavailable)
            assertTrue(vm.state.value.modelOptions.isEmpty())
            assertTrue(deps.writes.isEmpty())
            vm.close()
        }
    }

    test("switching to DeepSeek and back resolves title defaults in one CAS per choice") {
        runTest {
            val deps = TitlePorts()
            val protocol = ProviderProtocol.DeepSeekResponses
            val ds = titleCatalog("ds", protocol.responsesProtocol.builtInCatalog)
            deps.providerCatalogs.value += ds.copy(provider = ds.provider.copy(protocol = protocol))
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            val before = deps.settings.value
            vm.setProviderId("ds")
            val flash = SessionTitleSettings("ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
            assertEquals(before to flash, deps.writes.single())
            assertEquals(before, deps.settings.value)
            deps.drain()
            runCurrent()
            assertEquals(listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max), vm.state.value.reasoningOptions)
            vm.setReasoningEffort(ReasoningEffort.Auto)
            assertEquals(1, deps.failures.size)
            assertEquals(1, deps.writes.size)
            vm.setProviderId("p-1")
            val openAi = SessionTitleSettings("p-1", OpenAiModelId("first"), ReasoningEffort.Low)
            assertEquals(flash to openAi, deps.writes.last())
            deps.drain()
            vm.setProviderId(null)
            deps.drain()
            assertEquals(openAi.copy(providerId = null), deps.settings.value)
            vm.close()
        }
    }

    test("without a catalog default the explicit effort completes the pending model in one write") {
        runTest {
            val deps = TitlePorts()
            deps.settings.value = SessionTitleSettings("p-1", OpenAiModelId("first"))
            val current = deps.settings.value
            deps.providerCatalogs.value = listOf(titleCatalog("p-1", listOf(titleModel("new").copy(defaultReasoningLevel = null))))
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            vm.setModel(OpenAiModelId("new"))
            assertTrue(deps.writes.isEmpty())
            assertEquals(OpenAiModelId("new"), vm.state.value.pendingResponses?.model)
            vm.setReasoningEffort(ReasoningEffort.Max)
            assertEquals(current to SessionTitleSettings("p-1", OpenAiModelId("new"), ReasoningEffort.Max), deps.writes.single())
            deps.drain()
            assertEquals(deps.writes.single().second, deps.settings.value)
            vm.close()
        }
    }

    test("admission failures report their original causes once to the host") {
        runTest {
            val deps = TitlePorts()
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            val rejected = IllegalStateException("Application settings writer is closed.")
            deps.failure = rejected
            vm.setProviderId("p-1")
            assertSame(rejected, deps.failures.single())
            val failure = IllegalStateException("Remote title settings details")
            deps.failure = failure
            deps.settings.value = SessionTitleSettings("p-1", OpenAiModelId("first"))
            vm.setModel(OpenAiModelId("new"))
            assertEquals(2, deps.failures.size)
            assertSame(failure, deps.failures.last())
            assertTrue(deps.writes.isEmpty())
            vm.close()
            val next = createSessionTitleSettingsViewModel(deps, backgroundScope)
            next.dismissFailure()
            assertEquals(1, deps.dismissals)
            next.close()
        }
    }

    test("cancel propagates unchanged; owner cancel and close reject commands and freeze projection") {
        runTest {
            val deps = TitlePorts()
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val vm = createSessionTitleSettingsViewModel(deps, owner)
            val cancelled = CancellationException("cancel")
            deps.failure = cancelled
            assertSame(cancelled, assertFailsWith<CancellationException> { vm.setProviderId("p-1") })
            assertTrue(deps.failures.isEmpty())
            deps.failure = null
            vm.setProviderId("p-1")
            runCurrent()
            owner.cancel()
            runCurrent()
            assertTrue(vm.state.value.closed)
            val frozen = vm.state.value
            deps.settings.value = SessionTitleSettings(model = OpenAiModelId("later"))
            vm.setProviderId(null)
            vm.setModel(DefaultSessionTitleModel)
            vm.setReasoningEffort(ReasoningEffort.Low)
            vm.dismissFailure()
            runCurrent()
            assertEquals(frozen, vm.state.value)
            assertEquals(1, deps.writes.size)
            vm.close()
            deps.drain()
            assertNull(deps.settings.value.providerId)
            assertEquals(OpenAiModelId("later"), deps.settings.value.model)
        }
    }
}

private fun titleModel(id: String) = ModelInfo(OpenAiModelId(id), id, ReasoningEffort.Low,
    listOf(ReasoningEffort.Low, ReasoningEffort.Max).map { ReasoningEffortPreset(it, it.wireName) })

private fun titleCatalog(id: String, models: List<ModelInfo>) = ProviderCatalogEntry(
    provider = ProviderSummary(
        id = id,
        label = id,
        protocol = ProviderProtocol.CodexApi,
        capabilities = setOf(ProviderCapability.Llm),
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
        baseUrl = "https://relay.example/v1",
        updatedAt = Instant.fromEpochMilliseconds(0L),
    ),
    baseModels = models,
    catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, models.size),
)

private class TitlePorts : SessionTitleSettingsDependencies {
    override val settings = MutableStateFlow(SessionTitleSettings())
    override val providerCatalogs = MutableStateFlow(listOf(titleCatalog("p-1", listOf(titleModel("first"), titleModel("new")))))
    val writes = mutableListOf<Pair<SessionTitleSettings, SessionTitleSettings>>()
    val failures = mutableListOf<Throwable>()
    private val queue = mutableListOf<() -> Unit>()
    var dismissals = 0
    var failure: Throwable? = null

    override fun setSettings(expected: SessionTitleSettings, requested: SessionTitleSettings) {
        failure?.let { throw it }
        writes += expected to requested
        queue += { settings.compareAndSet(expected, requested) }
    }

    override fun reportFailure(failure: Throwable) {
        failures += failure
    }

    override fun dismissFailure() {
        dismissals++
    }

    fun drain() {
        queue.toList().forEach { it() }
        queue.clear()
    }
}
