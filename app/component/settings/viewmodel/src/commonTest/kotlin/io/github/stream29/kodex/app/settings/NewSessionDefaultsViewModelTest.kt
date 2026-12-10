@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

val newSessionDefaultsViewModelTest by testSuite {
    test("canonical defaults and per-provider model catalog; only defaults change revision") {
        runTest {
            val ports = DefaultsPorts()
            ports.providerCatalogs.value = listOf(
                catalog("p-a", listOf(info("z"), info("a"), info("z"))),
                catalog("p-b", listOf(info("b-1"), info("b-2"))),
            )
            ports.defaults.value = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(providerId = "p-a", model = OpenAiModelId("current")))
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                assertEquals(ports.defaults.value, vm.state.value.settings)
                assertEquals(listOf("p-a", "p-b"), vm.state.value.providerOptions.map { it.id })
                assertEquals(listOf("z", "a", "current"), vm.state.value.modelOptions.map { it.value })
                assertFalse(vm.state.value.selectedProviderUnavailable)

                ports.providerCatalogs.value = listOf(
                    catalog("p-a", listOf(info("a"), info("current"))),
                    catalog("p-b", listOf(info("b-1"), info("b-2"))),
                )
                runCurrent()
                assertEquals(0L, vm.state.value.revision)
                assertEquals(listOf("a", "current"), vm.state.value.modelOptions.map { it.value })

                // Switching provider to p-b dynamically projects p-b's models
                ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(providerId = "p-b"))
                runCurrent()
                assertEquals(1L, vm.state.value.revision)
                assertEquals(listOf("b-1", "b-2", "current"), vm.state.value.modelOptions.map { it.value })

                // Unavailable provider is explicitly flagged while retaining current model
                ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(providerId = "deleted-provider"))
                runCurrent()
                assertTrue(vm.state.value.selectedProviderUnavailable)
                assertEquals(listOf(OpenAiModelId("current")), vm.state.value.modelOptions)
            } finally {
                vm.close()
            }
        }
    }

    test("updateProvider admits providerId and adapts model when target catalog omits current model") {
        runTest {
            val ports = DefaultsPorts()
            ports.providerCatalogs.value = listOf(
                catalog("p-a", listOf(info("current"), info("a-2"))),
                catalog("p-b", listOf(info("b-1"), info("b-2"))),
            )
            ports.defaults.value = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(providerId = "p-a", model = OpenAiModelId("current")))
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                vm.updateProvider(0, "p-b")
                assertEquals(
                    listOf<Pair<String, Pair<Any?, Any?>>>(
                        "provider" to ("p-a" to "p-b"),
                        "model" to (OpenAiModelId("current") to OpenAiModelId("b-1")),
                    ),
                    ports.admissions,
                )
            } finally {
                vm.close()
            }
        }
    }

    test("all field admissions capture canonical field baselines without optimistic update") {
        runTest {
            val ports = DefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                val original = ports.defaults.value
                val provider = original.providerConfig as AgentProviderSelection.Responses
                vm.updateProvider(0, "p-new")
                vm.updateModel(0, OpenAiModelId("next"))
                vm.updateReasoningEffort(0, ReasoningEffort.Max)
                vm.updateServiceTier(0, ServiceTier.Flex)
                vm.updateRequestUserInputMode(0, RequestUserInputMode.NoQuestion)
                assertEquals(
                    listOf<Pair<String, Pair<Any?, Any?>>>(
                        "provider" to (provider.providerId to "p-new"),
                        "model" to (provider.model to OpenAiModelId("next")),
                        "effort" to (provider.reasoningEffort to ReasoningEffort.Max),
                        "tier" to (provider.serviceTier to ServiceTier.Flex),
                        "questions" to (original.requestUserInputMode to RequestUserInputMode.NoQuestion),
                    ),
                    ports.admissions,
                )
                assertEquals(original, vm.state.value.settings)
                assertEquals(0L, vm.state.value.revision)
            } finally {
                vm.close()
            }
        }
    }

    test("stale commands are rejected even before observation runs; catalog change does not stale commands") {
        runTest {
            val ports = DefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                vm.updateModel(1, OpenAiModelId("stale"))
                ports.providerCatalogs.value = listOf(catalog("p-1", listOf(info("catalog"))))
                vm.updateModel(0, OpenAiModelId("admitted"))
                ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(serviceTier = ServiceTier.Fast))
                vm.updateModel(0, OpenAiModelId("old"))
                assertEquals(1L, vm.state.value.revision)
                assertEquals(1, ports.admissions.size)
            } finally {
                vm.close()
            }
        }
    }

    test("ordinary synchronous failures use shared authority while cancellation propagates without reporting") {
        runTest {
            val ports = DefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                val expected = IllegalStateException("admission")
                ports.failure = expected
                vm.updateModel(0, OpenAiModelId("failed"))
                assertEquals(listOf<Throwable>(expected), ports.failures)
                assertSame(ports.operationFailure, vm.operationFailure)
                assertTrue(vm.operationFailure.value)
                vm.dismissOperationFailure()
                assertFalse(vm.operationFailure.value)
                ports.failure = CancellationException("cancel")
                assertFailsWith<CancellationException> { vm.updateServiceTier(0, ServiceTier.Fast) }
                assertEquals(1, ports.failures.size)
            } finally {
                vm.close()
            }
        }
    }

    test("child close freezes projection while accepted queue drains frozen payloads") {
        runTest {
            val ports = DefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            val original = vm.state.value
            vm.updateModel(0, OpenAiModelId("queued"))
            vm.updateServiceTier(0, ServiceTier.Fast)
            vm.close()
            vm.close()
            vm.updateReasoningEffort(0, ReasoningEffort.High)
            vm.dismissOperationFailure()
            assertEquals(2, ports.pending.size)
            ports.drain()
            ports.providerCatalogs.value = listOf(catalog("p-1", listOf(info("after-close"))))
            runCurrent()
            assertEquals(OpenAiModelId("queued"), (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).model)
            assertEquals(ServiceTier.Fast, (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).serviceTier)
            assertEquals(original.copy(active = false), vm.state.value)
            assertEquals(2, ports.admissions.size)
        }
    }
}

private fun info(value: String) = ModelInfo(OpenAiModelId(value), value)

private fun catalog(id: String, models: List<ModelInfo>) = ProviderCatalogEntry(
    provider = ProviderSummary(
        id = id,
        label = id,
        protocol = ProviderProtocol.CodexApi,
        capabilities = setOf(ProviderCapability.Llm),
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
        baseUrl = "https://relay.example/v1",
        updatedAt = Instant.fromEpochMilliseconds(0L),
    ),
    models = models,
    catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, models.size),
)

private class DefaultsPorts : NewSessionDefaultsDependencies {
    override val defaults = MutableStateFlow(KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("current"))))
    override val providerCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
    override val operationFailure = MutableStateFlow(false)
    val admissions = mutableListOf<Pair<String, Pair<Any?, Any?>>>()
    val pending = mutableListOf<() -> Unit>()
    val failures = mutableListOf<Throwable>()
    var result = true
    var failure: Throwable? = null

    private fun admit(
        field: String,
        expected: Any?,
        requested: Any?,
        apply: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ): Boolean {
        failure?.let { throw it }
        admissions += field to (expected to requested)
        if (result) pending += { defaults.value = apply(defaults.value) }
        return result
    }

    fun drain() {
        pending.toList().forEach { it() }
        pending.clear()
    }

    override fun admitProvider(expected: String?, requested: String?) =
        admit("provider", expected, requested) { if ((it.providerConfig as AgentProviderSelection.Responses).providerId == expected) it.copy(providerConfig = (it.providerConfig as AgentProviderSelection.Responses).copy(providerId = requested)) else it }

    override fun admitModel(expected: OpenAiModelId, requested: OpenAiModelId) =
        admit("model", expected, requested) { if ((it.providerConfig as AgentProviderSelection.Responses).model == expected) it.copy(providerConfig = (it.providerConfig as AgentProviderSelection.Responses).copy(model = requested)) else it }

    override fun admitReasoningEffort(expected: ReasoningEffort, requested: ReasoningEffort) =
        admit("effort", expected, requested) {
            if ((it.providerConfig as AgentProviderSelection.Responses).reasoningEffort == expected) it.copy(providerConfig = (it.providerConfig as AgentProviderSelection.Responses).copy(reasoningEffort = requested)) else it
        }

    override fun admitServiceTier(expected: ServiceTier, requested: ServiceTier) =
        admit("tier", expected, requested) { if ((it.providerConfig as AgentProviderSelection.Responses).serviceTier == expected) it.copy(providerConfig = (it.providerConfig as AgentProviderSelection.Responses).copy(serviceTier = requested)) else it }

    override fun admitRequestUserInputMode(expected: RequestUserInputMode, requested: RequestUserInputMode) =
        admit("questions", expected, requested) {
            if (it.requestUserInputMode == expected) it.copy(requestUserInputMode = requested) else it
        }

    override fun reportFailure(failure: Throwable) {
        failures += failure
        operationFailure.value = true
    }

    override fun dismissFailure() {
        operationFailure.value = false
    }
}
