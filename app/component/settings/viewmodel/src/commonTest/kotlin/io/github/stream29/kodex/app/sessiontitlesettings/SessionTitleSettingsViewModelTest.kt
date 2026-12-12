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
    test("disabled shows only the stored model; selected provider shows its catalog and stored model") {
        runTest {
            val deps = TitlePorts()
            val first = OpenAiModelId("first")
            val other = OpenAiModelId("other-model")
            deps.providerCatalogs.value = listOf(
                titleCatalog("p-1", listOf(ModelInfo(first, "first"), ModelInfo(first, "duplicate"))),
                titleCatalog("p-2", listOf(ModelInfo(other, "other"))),
            )
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            assertEquals(DefaultSessionTitleModel, vm.state.value.effectiveModel)
            assertEquals(listOf("p-1", "p-2"), vm.state.value.providerOptions.map { it.id })
            assertEquals(listOf(DefaultSessionTitleModel), vm.state.value.modelOptions)
            runCurrent()

            deps.settings.value = deps.settings.value.copy(providerId = "p-1")
            runCurrent()
            assertEquals(listOf(first, DefaultSessionTitleModel), vm.state.value.modelOptions)
            // Switch to p-2 -> model options dynamically project p-2's catalog
            deps.settings.value = deps.settings.value.copy(providerId = "p-2")
            runCurrent()
            assertEquals(listOf(other, DefaultSessionTitleModel), vm.state.value.modelOptions)
            assertFalse(vm.state.value.selectedProviderUnavailable)

            val unavailable = OpenAiModelId("unavailable")
            deps.settings.value = deps.settings.value.copy(providerId = "missing-provider", model = unavailable)
            runCurrent()
            assertTrue(vm.state.value.selectedProviderUnavailable)
            assertEquals(unavailable, vm.state.value.effectiveModel)
            assertEquals(listOf(unavailable), vm.state.value.modelOptions)
            assertTrue(deps.modelsWritten.isEmpty())
            assertTrue(deps.providersWritten.isEmpty())
            vm.close()
        }
    }

    test("setProviderId admits provider baseline and adapts model when target catalog omits effective model") {
        runTest {
            val deps = TitlePorts()
            deps.providerCatalogs.value = listOf(
                titleCatalog("p-1", listOf(ModelInfo(OpenAiModelId("m-1"), "m-1"))),
                titleCatalog("p-2", listOf(ModelInfo(OpenAiModelId("m-2"), "m-2"))),
            )
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            vm.setProviderId("p-2")
            assertEquals(listOf<Pair<String?, String?>>(null to "p-2"), deps.providersWritten)
            assertEquals(listOf(DefaultSessionTitleModel to OpenAiModelId("m-2")), deps.modelsWritten)
            deps.drain()
            vm.setProviderId(null)
            deps.drain()
            assertNull(deps.settings.value.providerId)
            assertEquals(OpenAiModelId("m-2"), deps.settings.value.model)
            assertEquals(1, deps.modelsWritten.size)
            vm.close()
        }
    }

    test("fixed reasoning options do not depend on model support or auto-correct custom effort") {
        runTest {
            val deps = TitlePorts()
            val custom = ReasoningEffort.Custom("provider-effort")
            deps.settings.value = deps.settings.value.copy(reasoningEffort = custom)
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            assertEquals(custom, vm.state.value.reasoningEffort)
            assertEquals(
                listOf(
                    ReasoningEffort.None, ReasoningEffort.Minimal, ReasoningEffort.Low,
                    ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.XHigh, ReasoningEffort.Max,
                ),
                vm.state.value.reasoningOptions,
            )
            assertTrue(deps.reasoningWritten.isEmpty())
            vm.close()
        }
    }

    test("disabled controls do not reject public commands and baselines use current field") {
        runTest {
            val deps = TitlePorts()
            val vm = createSessionTitleSettingsViewModel(deps, backgroundScope)
            val original = OpenAiModelId("original")
            val updated = OpenAiModelId("updated")
            deps.settings.value = deps.settings.value.copy(model = original, reasoningEffort = ReasoningEffort.High)
            vm.setModel(updated)
            vm.setReasoningEffort(ReasoningEffort.Max)
            assertEquals(original to updated, deps.modelsWritten.single())
            assertEquals(ReasoningEffort.High to ReasoningEffort.Max, deps.reasoningWritten.single())
            assertNull(vm.state.value.providerId)
            assertEquals(DefaultSessionTitleModel, vm.state.value.effectiveModel)
            vm.close()
            deps.drain()
            assertNull(deps.settings.value.providerId)
            assertEquals(updated, deps.settings.value.model)
            assertEquals(ReasoningEffort.Max, deps.settings.value.reasoningEffort)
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
            vm.setModel(OpenAiModelId("new"))
            assertEquals(2, deps.failures.size)
            assertSame(failure, deps.failures.last())
            assertTrue(deps.providersWritten.isEmpty())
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
            assertEquals(1, deps.providersWritten.size)
            assertTrue(deps.modelsWritten.isEmpty())
            vm.close()
            deps.drain()
            assertEquals("p-1", deps.settings.value.providerId)
            assertEquals(OpenAiModelId("later"), deps.settings.value.model)
        }
    }
}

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
    override val providerCatalogs = MutableStateFlow(emptyList<ProviderCatalogEntry>())
    val providersWritten = mutableListOf<Pair<String?, String?>>()
    val modelsWritten = mutableListOf<Pair<OpenAiModelId, OpenAiModelId>>()
    val reasoningWritten = mutableListOf<Pair<ReasoningEffort, ReasoningEffort>>()
    val failures = mutableListOf<Throwable>()
    private val queue = mutableListOf<() -> Unit>()
    var dismissals = 0
    var failure: Throwable? = null

    private fun admit(action: () -> Unit) {
        failure?.let { throw it }
        action()
    }

    override fun setProviderId(expected: String?, providerId: String?) = admit {
        providersWritten += expected to providerId
        queue += { settings.value = settings.value.copy(providerId = providerId) }
    }

    override fun setModel(expected: OpenAiModelId, model: OpenAiModelId) = admit {
        modelsWritten += expected to model
        queue += { settings.value = settings.value.copy(model = model) }
    }

    override fun setReasoningEffort(expected: ReasoningEffort, reasoningEffort: ReasoningEffort) = admit {
        reasoningWritten += expected to reasoningEffort
        queue += { settings.value = settings.value.copy(reasoningEffort = reasoningEffort) }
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
