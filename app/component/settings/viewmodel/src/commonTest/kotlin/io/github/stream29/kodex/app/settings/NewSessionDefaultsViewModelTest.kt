@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
                assertEquals(listOf("z", "a"), vm.state.value.modelOptions.map { it.value })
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
                assertEquals(listOf("b-1", "b-2"), vm.state.value.modelOptions.map { it.value })

                // Unavailable provider is explicitly flagged while retaining current model
                ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(providerId = "deleted-provider"))
                runCurrent()
                assertTrue(vm.state.value.selectedProviderUnavailable)
                assertTrue(vm.state.value.modelOptions.isEmpty())
            } finally {
                vm.close()
            }
        }
    }

    test("updateProvider admits the environment, provider and adapted model in a single execution write") {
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
                    Triple(ports.defaults.value, null, AgentProviderSelection.Responses(providerId = "p-b", model = OpenAiModelId("b-1"))),
                    ports.executionAdmissions.single(),
                )
                assertTrue(ports.admissions.isEmpty())
            } finally {
                vm.close()
            }
        }
    }

    test("DeepSeek switch uses one execution write, requires explicit effort without a default and rejects withdrawn options") {
        runTest {
            val ports = DefaultsPorts()
            val seed = catalog("ds", emptyList())
            val ds = seed.copy(provider = seed.provider.copy(protocol = ProviderProtocol.DeepSeekResponses),
                baseModels = ProviderProtocol.DeepSeekResponses.responsesProtocol.builtInCatalog)
            val manual = info("manual").copy(defaultReasoningLevel = null)
            ports.providerCatalogs.value += ds.copy(baseModels = ds.baseModels + manual + ModelInfo(OpenAiModelId("extra"), "extra"))
            val vm = createNewSessionDefaultsViewModel(ports, backgroundScope)
            vm.updateProvider(0, "ds")
            val selected = AgentProviderSelection.Responses("ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
            assertEquals(Triple(ports.defaults.value, null, selected), ports.executionAdmissions.single())
            ports.drain()
            runCurrent()
            assertEquals(listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max), vm.state.value.reasoningOptions)
            assertEquals(listOf(ServiceTier.Default), vm.state.value.serviceTierOptions)
            assertFalse(OpenAiModelId("extra") in vm.state.value.modelOptions)
            vm.updateServiceTier(vm.state.value.revision, ServiceTier.Fast)
            vm.updateReasoningEffort(vm.state.value.revision, ReasoningEffort.None)
            assertEquals(2, ports.failures.size)
            vm.updateModel(vm.state.value.revision, manual.slug)
            assertEquals(manual.slug, vm.state.value.pendingResponses?.model)
            assertEquals(1, ports.executionAdmissions.size)
            vm.updateReasoningEffort(vm.state.value.revision, ReasoningEffort.Max)
            assertEquals(selected.copy(model = manual.slug, reasoningEffort = ReasoningEffort.Max), ports.executionAdmissions.last().third)
            ports.drain()
            ports.providerCatalogs.value = listOf(ds.copy(baseModels = emptyList()))
            runCurrent()
            assertTrue(vm.state.value.modelOptions.isEmpty())
            assertTrue(vm.state.value.reasoningOptions.isEmpty())
            assertTrue(vm.state.value.serviceTierOptions.isEmpty())
            vm.close()
        }
    }

    test("all field admissions capture canonical field baselines without optimistic update") {
        runTest {
            val ports = DefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                val original = ports.defaults.value
                val provider = original.providerConfig as AgentProviderSelection.Responses
                vm.updateModel(0, OpenAiModelId("next"))
                vm.updateReasoningEffort(0, ReasoningEffort.Max)
                vm.updateServiceTier(0, ServiceTier.Flex)
                vm.updateRequestUserInputMode(0, RequestUserInputMode.NoQuestion)
                assertEquals(
                    listOf<Pair<String, Pair<Any?, Any?>>>(
                        "questions" to (original.requestUserInputMode to RequestUserInputMode.NoQuestion),
                    ),
                    ports.admissions,
                )
                assertEquals(listOf(
                    provider.copy(model = OpenAiModelId("next")),
                    provider.copy(reasoningEffort = ReasoningEffort.Max),
                    provider.copy(serviceTier = ServiceTier.Flex),
                ), ports.executionAdmissions.map { it.third })
                assertTrue(ports.executionAdmissions.all { it.first == original })
                assertEquals(original, vm.state.value.settings)
                assertEquals(0L, vm.state.value.revision)
            } finally {
                vm.close()
            }
        }
    }

    test("staged Automatic excludes ACP clients and can switch to Automatic provider") {
        runTest {
            val ports = acpDefaultsPorts()
            val original = ports.defaults.value
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                assertEquals(listOf("bound"), vm.state.value.acpClients.map { it.id })
                vm.updateDefaultEnvironment(0, null)
                val staged = vm.state.value
                assertEquals(PendingDefaultEnvironment(null), staged.pendingEnvironment)
                assertNull(staged.effectiveEnvironmentId)
                assertTrue(staged.acpClients.isEmpty())
                assertEquals(original, staged.settings)
                assertTrue(ports.executionAdmissions.isEmpty())
                vm.selectAcpClient(staged.revision, "bound")
                vm.selectAcpClient(staged.revision, "other")
                vm.updateProvider(staged.revision, "non-llm")
                assertTrue(ports.executionAdmissions.isEmpty())
                vm.updateProvider(staged.revision, null)
                val expected = AgentProviderSelection.Responses(model = OpenAiModelId("target"))
                assertEquals(Triple(original, null, expected), ports.executionAdmissions.single())
                assertNull(vm.state.value.pendingEnvironment)
                assertEquals(original, ports.defaults.value)
                ports.drain()
                runCurrent()
                assertEquals(original.copy(defaultEnvironmentId = null, providerConfig = expected), vm.state.value.settings)
            } finally {
                vm.close()
            }
        }
    }

    test("staged environment filters ACP, blocks offline clients and commits a valid ACP via one admission") {
        runTest {
            val ports = acpDefaultsPorts()
            val original = ports.defaults.value
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                vm.updateDefaultEnvironment(0, "env-2")
                val staged = vm.state.value
                assertEquals("env-2", staged.effectiveEnvironmentId)
                assertEquals(listOf("other" to true, "offline" to false), staged.acpClients.map { it.id to it.online })
                vm.selectAcpClient(0, "other")
                vm.selectAcpClient(staged.revision, "offline")
                vm.selectAcpClient(staged.revision, "bound")
                val hosts = ports.environments.value
                ports.environments.value = hosts.map { if (it.environmentId.value == "env-2") it.copy(status = EnvironmentStatus.Offline) else it }
                vm.selectAcpClient(staged.revision, "other")
                assertTrue(ports.executionAdmissions.isEmpty())
                assertTrue(vm.state.value.acpClients.none { it.online })
                ports.environments.value = hosts
                ports.result = false
                vm.selectAcpClient(staged.revision, "other")
                assertNull(vm.state.value.pendingEnvironment)
                assertEquals("Defaults writes are closed.", ports.failures.single().message)
                ports.result = true
                vm.updateDefaultEnvironment(vm.state.value.revision, "env-2")
                vm.selectAcpClient(vm.state.value.revision, "other")
                val expected = AgentProviderConfig.Acp("other", mapOf("mode" to "default"))
                assertEquals(Triple(original, "env-2", expected), ports.executionAdmissions.last())
                assertEquals(1, ports.pending.size)
                assertNull(vm.state.value.pendingEnvironment)
                ports.drain()
                runCurrent()
                assertEquals(original.copy(defaultEnvironmentId = "env-2", providerConfig = expected), vm.state.value.settings)
            } finally {
                vm.close()
            }
        }
    }

    test("returning, hiding or external defaults updates discard staging without writing") {
        runTest {
            val ports = acpDefaultsPorts()
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                vm.updateDefaultEnvironment(0, null)
                vm.updateDefaultEnvironment(vm.state.value.revision, "env-1")
                assertNull(vm.state.value.pendingEnvironment)
                vm.updateDefaultEnvironment(vm.state.value.revision, "env-2")
                vm.hidePage()
                assertNull(vm.state.value.pendingEnvironment)
                vm.updateDefaultEnvironment(vm.state.value.revision, "env-2")
                val staleRevision = vm.state.value.revision
                ports.defaults.value = ports.defaults.value.copy(requestUserInputMode = RequestUserInputMode.NoQuestion)
                vm.updateProvider(staleRevision, "responses")
                assertNull(vm.state.value.pendingEnvironment)
                assertEquals("env-1", vm.state.value.effectiveEnvironmentId)
                assertTrue(ports.executionAdmissions.isEmpty())
            } finally {
                vm.close()
            }
        }
    }

    test("changing the Responses default environment preserves its provider and filters ACP") {
        runTest {
            val ports = acpDefaultsPorts()
            val original = KodexNewSessionSettings()
            ports.defaults.value = original
            val vm = createNewSessionDefaultsViewModel(ports, this)
            try {
                assertTrue(vm.state.value.acpClients.isEmpty())
                vm.updateDefaultEnvironment(0, "env-2")
                assertEquals(Triple(original, "env-2", original.providerConfig), ports.executionAdmissions.single())
                assertNull(vm.state.value.pendingEnvironment)
                ports.drain()
                runCurrent()
                assertEquals(listOf("other", "offline"), vm.state.value.acpClients.map { it.id })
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
                ports.providerCatalogs.value = listOf(catalog("p-1", listOf(info("admitted"))))
                vm.updateModel(0, OpenAiModelId("admitted"))
                ports.defaults.value = ports.defaults.value.copy(providerConfig = (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).copy(serviceTier = ServiceTier.Fast))
                vm.updateModel(0, OpenAiModelId("old"))
                assertEquals(1L, vm.state.value.revision)
                assertEquals(1, ports.executionAdmissions.size)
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
                assertTrue(ports.operationFailure.value)
                vm.dismissOperationFailure()
                assertFalse(ports.operationFailure.value)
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
            assertEquals(ServiceTier.Default, (ports.defaults.value.providerConfig as AgentProviderSelection.Responses).serviceTier)
            assertEquals(original.copy(active = false), vm.state.value)
            assertEquals(2, ports.executionAdmissions.size)
        }
    }
}

private fun info(value: String) = ModelInfo(
    OpenAiModelId(value), value, ReasoningEffort.Medium,
    listOf(ReasoningEffort.Medium, ReasoningEffort.Max).map { ReasoningEffortPreset(it, it.wireName) },
    listOf(ServiceTier.Fast, ServiceTier.Flex).map { ModelServiceTier(it.requestValue, "", "") },
)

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
    baseModels = models,
    catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, models.size),
)

private class DefaultsPorts : NewSessionDefaultsDependencies {
    override val defaults = MutableStateFlow(KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("current"))))
    override val providerCatalogs = MutableStateFlow(listOf(catalog("p-1", listOf("current", "next", "queued", "failed").map(::info))))
    val operationFailure = MutableStateFlow(false)
    override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    override val acpClients = MutableStateFlow<List<AcpClientConfig>>(emptyList())
    val admissions = mutableListOf<Pair<String, Pair<Any?, Any?>>>()
    val executionAdmissions = mutableListOf<Triple<KodexNewSessionSettings, String?, AgentProviderSelection>>()
    val pending = mutableListOf<() -> Unit>()
    val failures = mutableListOf<Throwable>()
    var result = true
    var failure: Throwable? = null

    private fun admit(
        field: String,
        expected: Any?,
        requested: Any?,
        apply: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        failure?.let { throw it }
        check(result) { "Defaults writes are closed." }
        admissions += field to (expected to requested)
        pending += { defaults.value = apply(defaults.value) }
    }

    fun drain() {
        pending.toList().forEach { it() }
        pending.clear()
    }

    override fun admitExecutionDefaults(
        expected: KodexNewSessionSettings,
        environmentId: String?,
        providerConfig: AgentProviderSelection,
    ) {
        failure?.let { throw it }
        check(result) { "Defaults writes are closed." }
        executionAdmissions += Triple(expected, environmentId, providerConfig)
        pending += {
            val current = defaults.value
            if (current.defaultEnvironmentId == expected.defaultEnvironmentId && current.providerConfig == expected.providerConfig) {
                defaults.value = current.copy(defaultEnvironmentId = environmentId, providerConfig = providerConfig)
            }
        }
    }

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

private fun acpDefaultsPorts() = DefaultsPorts().apply {
    defaults.value = KodexNewSessionSettings(defaultEnvironmentId = "env-1", providerConfig = AgentProviderConfig.Acp("bound"))
    environments.value = listOf(settingsEnvironment("env-1"), settingsEnvironment("env-2"))
    acpClients.value = listOf(
        settingsAcpClient("bound", "env-1"),
        settingsAcpClient("other", "env-2"),
        settingsAcpClient("offline", "env-2", online = false),
        settingsAcpClient("third", "env-3"),
    )
    val responses = catalog("responses", listOf(info("target")))
    providerCatalogs.value = listOf(responses, responses.copy(
        provider = responses.provider.copy(id = "non-llm", capabilities = setOf(ProviderCapability.Image)),
    ))
}
