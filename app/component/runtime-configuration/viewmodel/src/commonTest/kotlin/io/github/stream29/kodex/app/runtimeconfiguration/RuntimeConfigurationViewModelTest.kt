@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

val runtimeConfigurationViewModelTest by testSuite {
    test("model selection preserves the original structured rejection and only invokes the port once") {
        runTest {
            val dependencies = RuntimePorts()
            val vm = createRuntimeConfigurationViewModel(dependencies, backgroundScope)
            val selection = RuntimeMenuSelection.ResponsesModel(
                "provider", OpenAiModelId("next"), ReasoningEffort.High, ServiceTier.Fast,
            )
            val original = vm.state.value
            for (reason in listOf(ReconfigureAgentExecutionRejection.AgentBusy, ReconfigureAgentExecutionRejection.ProviderUnavailable)) {
                val rejection = ReconfigureAgentExecutionResult.Rejected(reason, "Backend detail")
                val result = RuntimeConfigurationResult.Rejected(rejection, "Backend detail")
                dependencies.result = result
                assertSame(result, vm.select(selection))
                assertEquals(original, vm.state.value)
            }
            dependencies.result = RuntimeConfigurationResult.Applied
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(selection))
            vm.close()
            assertEquals(RuntimeConfigurationResult.Closed, vm.select(selection))
            assertEquals(List(3) { ModelTuple("provider", OpenAiModelId("next"), ReasoningEffort.High, ServiceTier.Fast) }, dependencies.tuples)
        }
    }
    test("multi-provider catalog isolates models per provider, filters non-LLM providers, and projects 4-level cascade") {
        runTest {
            val deps = RuntimePorts()
            val custom = ReasoningEffort.Custom("retained-custom")
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "p-oauth",
                model = OpenAiModelId("current"),
                reasoning = custom,
                tier = ServiceTier.Flex,
                requestUserInputMode = RequestUserInputMode.NoQuestion,
            )
            deps.providerCatalog.value = listOf(
                providerEntry(
                    id = "p-oauth",
                    label = "ChatGPT Plus",
                    protocol = ProviderProtocol.ChatGptOAuth,
                    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
                    models = listOf(
                        info("shared-model", listOf(ReasoningEffort.Low, ReasoningEffort.Max), ServiceTier.Fast),
                        info("first", emptyList()),
                        info("shared-model", listOf(ReasoningEffort.High), ServiceTier.Flex),
                    ),
                ),
                providerEntry(
                    id = "p-image-only",
                    label = "Image Only",
                    protocol = ProviderProtocol.CodexApi,
                    capabilities = setOf(ProviderCapability.Image),
                    models = listOf(info("gpt-image-1", emptyList())),
                ),
                providerEntry(
                    id = "p-relay",
                    label = "Code4AI",
                    protocol = ProviderProtocol.CodexApi,
                    capabilities = setOf(ProviderCapability.Llm),
                    models = listOf(
                        info("shared-model", listOf(ReasoningEffort.Medium), ServiceTier.Default),
                    ),
                ),
                providerEntry(
                    id = "p-oauth",
                    label = "Duplicate Provider Ignored",
                    protocol = ProviderProtocol.ChatGptOAuth,
                    capabilities = setOf(ProviderCapability.Llm),
                    models = listOf(info("ignored-model", listOf(ReasoningEffort.High))),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()

            assertEquals(listOf("p-oauth", "p-relay"), vm.state.value.providerOptions.map { it.providerId })
            val oauthModels = vm.state.value.providerOptions[0].models
            assertEquals(listOf("shared-model", "first", "current"), oauthModels.map { it.model.value })
            assertEquals(listOf(ReasoningEffort.Low, ReasoningEffort.Max), oauthModels[0].efforts)
            assertEquals(listOf(ServiceTier.Default, ServiceTier.Fast), oauthModels[0].tiers)
            assertEquals(listOf(custom), oauthModels[1].efforts)
            assertEquals(listOf(custom), oauthModels[2].efforts)
            assertEquals(listOf(ServiceTier.Default), oauthModels[2].tiers)

            // Relay provider keeps its own isolated model capabilities without inheriting current model.
            val relayModels = vm.state.value.providerOptions[1].models
            assertEquals(listOf("shared-model"), relayModels.map { it.model.value })
            assertEquals(listOf(ReasoningEffort.Medium), relayModels[0].efforts)

            val controls = vm.controls.value
            assertEquals(2, controls.size)
            val cascade = assertIs<RuntimeMenuControl.Cascade>(controls[0])
            assertEquals("responses_model", cascade.id)
            assertEquals("ChatGPT Plus / current retained-custom flex", cascade.triggerLabel)
            assertFalse('\u00B7' in cascade.triggerLabel)
            assertEquals(listOf("ChatGPT Plus", "Code4AI"), cascade.roots.map { it.label })

            // Traverse 4 levels: Provider -> Model -> Effort -> Tier
            val relayBranch = assertIs<RuntimeMenuOption.Branch>(cascade.roots[1])
            assertFalse(relayBranch.selected)
            val relayModelBranch = assertIs<RuntimeMenuOption.Branch>(relayBranch.children().single())
            assertEquals("shared-model", relayModelBranch.label)
            val relayEffortBranch = assertIs<RuntimeMenuOption.Branch>(relayModelBranch.children().single())
            assertEquals("medium", relayEffortBranch.label)
            val relayTierLeaf = assertIs<RuntimeMenuOption.Leaf>(relayEffortBranch.children().single())
            assertEquals(
                RuntimeMenuSelection.ResponsesModel(
                    providerId = "p-relay",
                    model = OpenAiModelId("shared-model"),
                    effort = ReasoningEffort.Medium,
                    tier = ServiceTier.Default,
                ),
                relayTierLeaf.selection,
            )

            // Dispatch via vm.select(...)
            vm.select(relayTierLeaf.selection)
            assertEquals(
                listOf(ModelTuple("p-relay", OpenAiModelId("shared-model"), ReasoningEffort.Medium, ServiceTier.Default)),
                deps.tuples,
            )

            val questionsPicker = assertIs<RuntimeMenuControl.Picker>(controls[1])
            assertEquals("questions_mode", questionsPicker.id)
            assertEquals("no question", questionsPicker.triggerLabel)
            assertEquals(2, questionsPicker.choices.size)
            vm.select(questionsPicker.choices.first().selection)
            assertEquals(listOf(RequestUserInputMode.AskUser), deps.modes)

            vm.close()
        }
    }

    test("empty provider catalog falls back to 3-level model cascade and retains effort without correction") {
        runTest {
            val deps = RuntimePorts()
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()
            assertEquals(
                RuntimeConfigurationModelOption(
                    OpenAiModelId("current"), listOf(ReasoningEffort.High), listOf(ServiceTier.Default),
                ),
                vm.state.value.modelOptions.single(),
            )
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("current high", cascade.triggerLabel)
            val modelBranch = assertIs<RuntimeMenuOption.Branch>(cascade.roots.single())
            assertEquals("current", modelBranch.label)
            val effortBranch = assertIs<RuntimeMenuOption.Branch>(modelBranch.children().single())
            assertEquals("high", effortBranch.label)
            val tierLeaf = assertIs<RuntimeMenuOption.Leaf>(effortBranch.children().single())
            assertEquals(
                RuntimeMenuSelection.ResponsesModel(null, OpenAiModelId("current"), ReasoningEffort.High, ServiceTier.Default),
                tierLeaf.selection,
            )
            vm.close()
        }
    }

    test("all canonical tiers derive from availableServiceTiers including unknown metadata") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "p-oauth",
                model = OpenAiModelId("current"),
                reasoning = ReasoningEffort.High,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            )
            deps.providerCatalog.value = listOf(
                providerEntry(
                    id = "p-oauth",
                    label = "ChatGPT",
                    models = listOf(
                        info("current", listOf(ReasoningEffort.Max), ServiceTier.Flex, ServiceTier.Fast).copy(
                            serviceTiers = listOf(
                                ModelServiceTier("future-tier", "Future", "Unknown"),
                                ModelServiceTier(ServiceTier.Flex.requestValue, "Flex", ""),
                                ModelServiceTier(ServiceTier.Fast.requestValue, "Fast", ""),
                                ModelServiceTier(ServiceTier.Fast.requestValue, "Duplicate", ""),
                                ModelServiceTier(ServiceTier.Ultrafast.requestValue, "Ultrafast", "Higher usage"),
                            ),
                        ),
                    ),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            assertEquals(ServiceTier.entries.toList(), vm.state.value.modelOptions.single().tiers)
            assertEquals(ReasoningEffort.High, vm.state.value.responsesConfiguration?.reasoning)
            // Single provider omits prefix in trigger label for compact bottom bars.
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("current high", cascade.triggerLabel)
            vm.close()
        }
    }

    test("ACP runner projects dynamic AcpConfigOption pickers with overrides and dispatches updates") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = RuntimeRunnerConfiguration.Acp(
                clientConfigId = "claude-code",
                clientName = "Claude Code",
                configOverrides = mapOf("mode" to "accept-edits"),
                configOptions = listOf(
                    AcpConfigOption(
                        id = "model",
                        name = "Model",
                        category = "model",
                        type = "select",
                        currentValue = "sonnet",
                        options = listOf(
                            AcpConfigChoice("sonnet", "Claude Sonnet"),
                            AcpConfigChoice("opus", "Claude Opus", "Deep reasoning"),
                        ),
                    ),
                    AcpConfigOption(
                        id = "mode",
                        name = "Mode",
                        category = "mode",
                        type = "select",
                        currentValue = "plan",
                        options = listOf(
                            AcpConfigChoice("plan", "Plan"),
                            AcpConfigChoice("accept-edits", "Accept Edits"),
                        ),
                    ),
                    AcpConfigOption(
                        id = "info",
                        name = "Protocol",
                        type = "text",
                        currentValue = "acp-v1",
                    ),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()

            assertTrue(vm.state.value.providerOptions.isEmpty())
            assertTrue(vm.state.value.modelOptions.isEmpty())
            val controls = vm.controls.value
            assertEquals(3, controls.size)

            val modelPicker = assertIs<RuntimeMenuControl.Picker>(controls[0])
            assertEquals("acp:model", modelPicker.id)
            assertEquals("Model: Claude Sonnet", modelPicker.triggerLabel)
            assertTrue(modelPicker.enabled)
            assertEquals(listOf(true, false), modelPicker.choices.map { it.selected })
            assertEquals(2, modelPicker.toMenuOptions().size)

            val modePicker = assertIs<RuntimeMenuControl.Picker>(controls[1])
            assertEquals("acp:mode", modePicker.id)
            assertEquals("Mode: Accept Edits", modePicker.triggerLabel)
            assertEquals(listOf(false, true), modePicker.choices.map { it.selected })

            val infoPicker = assertIs<RuntimeMenuControl.Picker>(controls[2])
            assertEquals("Protocol: acp-v1", infoPicker.triggerLabel)
            assertFalse(infoPicker.enabled)
            assertTrue(infoPicker.choices.isEmpty())

            vm.select(modelPicker.choices[1].selection)
            assertEquals(listOf("model" to "opus"), deps.acpUpdates)

            // Unavailable ACP client surfaces a disabled notice control.
            deps.runner.value = RuntimeRunnerConfiguration.Acp(
                clientConfigId = "deleted-client",
                unavailableReason = ExecutionUnavailableReason.AcpClientUnavailable("deleted-client"),
            )
            runCurrent()
            val unavailable = assertIs<RuntimeMenuControl.Picker>(vm.controls.value.single())
            assertFalse(unavailable.enabled)
            assertEquals("ACP client unavailable (deleted-client)", unavailable.triggerLabel)

            vm.close()
        }
    }

    test("provider unavailable surfaces recovery cascade without mutating saved configuration") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "deleted-provider",
                model = OpenAiModelId("gpt-5.4"),
                reasoning = ReasoningEffort.High,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
                unavailableReason = ExecutionUnavailableReason.ProviderUnavailable("deleted-provider"),
            )
            deps.providerCatalog.value = listOf(
                providerEntry(
                    id = "p-fallback",
                    label = "Relay",
                    protocol = ProviderProtocol.CodexApi,
                    models = listOf(info("gpt-5.4", listOf(ReasoningEffort.Medium))),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("Provider unavailable / gpt-5.4 high", cascade.triggerLabel)
            assertTrue(cascade.enabled)
            assertEquals(listOf("Relay"), cascade.roots.map { it.label })
            vm.close()
        }
    }

    test("close cancels local waits, clears controls, freezes projection and never closes borrowed owner") {
        runTest {
            val deps = RuntimePorts()
            deps.gate = CompletableDeferred()
            val ownerJob = Job(coroutineContext[Job])
            val vm = createRuntimeConfigurationViewModel(deps, CoroutineScope(coroutineContext + ownerJob))
            val tupleWait = async {
                vm.updateModelConfiguration("p1", OpenAiModelId("chosen"), ReasoningEffort.Max, ServiceTier.Fast)
            }
            val modeWait = async { vm.updateRequestUserInputMode(RequestUserInputMode.NoQuestion) }
            val acpWait = async { vm.updateAcpConfigOption("mode", "act") }
            runCurrent()
            vm.close()
            vm.close()
            assertFailsWith<CancellationException> { tupleWait.await() }
            assertFailsWith<CancellationException> { modeWait.await() }
            assertFailsWith<CancellationException> { acpWait.await() }
            assertTrue(ownerJob.isActive)
            assertFalse(deps.borrowedOwnerClosed)
            assertTrue(vm.state.value.closed)
            assertTrue(vm.controls.value.isEmpty())
            val frozen = vm.state.value
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "later",
                model = OpenAiModelId("later"),
                reasoning = ReasoningEffort.Low,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            )
            vm.updateModelConfiguration("ignored", OpenAiModelId("ignored"), ReasoningEffort.None, ServiceTier.Default)
            vm.updateRequestUserInputMode(RequestUserInputMode.AskUser)
            vm.updateAcpConfigOption("mode", "ignored")
            runCurrent()
            assertEquals(frozen, vm.state.value)
            assertTrue(vm.controls.value.isEmpty())
            assertEquals(1, deps.tuples.size)
            assertEquals(1, deps.modes.size)
            assertEquals(1, deps.acpUpdates.size)
            assertEquals(3, deps.cancelled)
            ownerJob.cancel()
        }
    }

    test("owner cancellation closes observation and cancels caller waits without touching the port") {
        runTest {
            val deps = RuntimePorts()
            deps.gate = CompletableDeferred()
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val vm = createRuntimeConfigurationViewModel(deps, owner)
            val wait = async { vm.updateRequestUserInputMode(RequestUserInputMode.NoQuestion) }
            runCurrent()
            owner.cancel()
            runCurrent()
            assertFailsWith<CancellationException> { wait.await() }
            assertTrue(vm.state.value.closed)
            assertTrue(vm.controls.value.isEmpty())
            assertFalse(deps.borrowedOwnerClosed)
            vm.updateRequestUserInputMode(RequestUserInputMode.AskUser)
            assertEquals(1, deps.modes.size)
            val closed = createRuntimeConfigurationViewModel(deps, owner)
            assertTrue(closed.state.value.closed)
            assertTrue(closed.controls.value.isEmpty())
            closed.updateRequestUserInputMode(RequestUserInputMode.AskUser)
            assertEquals(1, deps.modes.size)
        }
    }

    test("delayed tuple stays bound to old owner and target rejection and failures propagate unchanged") {
        runTest {
            val old = RuntimePorts()
            val replacement = RuntimePorts()
            val vm = createRuntimeConfigurationViewModel(old, backgroundScope)
            val replacementVm = createRuntimeConfigurationViewModel(replacement, backgroundScope)
            old.gate = CompletableDeferred()
            val selected = ModelTuple("p-1", OpenAiModelId("captured"), ReasoningEffort.Low, ServiceTier.Flex)
            val wait = async {
                vm.updateModelConfiguration(selected.providerId, selected.model, selected.effort, selected.tier)
            }
            runCurrent()
            old.providerCatalog.value = listOf(
                providerEntry("p-2", "Replacement", models = listOf(info("replacement-catalog", listOf(ReasoningEffort.Max)))),
            )
            old.gate!!.complete(Unit)
            wait.await()
            assertEquals(listOf(selected), old.tuples)
            assertTrue(replacement.tuples.isEmpty())
            val stale = IllegalStateException("exact binding invalidated")
            old.failure = stale
            assertSame(stale, assertFailsWith<IllegalStateException> {
                vm.updateRequestUserInputMode(RequestUserInputMode.NoQuestion)
            }.originalFailure())
            val failure = UnsupportedOperationException("original failure")
            old.failure = failure
            assertSame(failure, assertFailsWith<UnsupportedOperationException> {
                vm.updateModelConfiguration(selected.providerId, selected.model, selected.effort, selected.tier)
            }.originalFailure())
            old.failure = CancellationException("original cancellation")
            assertSame(old.failure, assertFailsWith<CancellationException> {
                vm.updateAcpConfigOption("mode", "act")
            }.originalFailure())
            assertTrue(replacement.modes.isEmpty())
            vm.close()
            replacementVm.close()
        }
    }
}

private data class ModelTuple(
    val providerId: String?,
    val model: OpenAiModelId,
    val effort: ReasoningEffort,
    val tier: ServiceTier,
)

private class RuntimePorts : RuntimeConfigurationDependencies, AutoCloseable {
    override val runner = MutableStateFlow<RuntimeRunnerConfiguration>(
        RuntimeRunnerConfiguration.Responses(
            providerId = null,
            model = OpenAiModelId("current"),
            reasoning = ReasoningEffort.High,
            tier = ServiceTier.Default,
            requestUserInputMode = RequestUserInputMode.AskUser,
        ),
    )
    override val providerCatalog = MutableStateFlow(emptyList<ProviderCatalogEntry>())
    val tuples = mutableListOf<ModelTuple>()
    val modes = mutableListOf<RequestUserInputMode>()
    val acpUpdates = mutableListOf<Pair<String, String>>()
    var gate: CompletableDeferred<Unit>? = null
    var failure: Throwable? = null
    var result: RuntimeConfigurationResult = RuntimeConfigurationResult.Applied
    var cancelled = 0
    var completed = 0
    var borrowedOwnerClosed = false

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult {
        failure?.let { throw it }
        tuples += ModelTuple(providerId, model, effort, tier)
        waitForReceipt()
        return result
    }

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        failure?.let { throw it }
        modes += mode
        waitForReceipt()
    }

    override suspend fun updateAcpConfigOption(configId: String, value: String) {
        failure?.let { throw it }
        acpUpdates += configId to value
        waitForReceipt()
    }

    private suspend fun waitForReceipt() {
        try {
            gate?.await()
            completed++
        } catch (cancel: CancellationException) {
            cancelled++
            throw cancel
        }
    }

    override fun close() {
        borrowedOwnerClosed = true
    }
}

private fun Throwable.originalFailure(): Throwable = generateSequence(this) { it.cause }.last()

private fun info(name: String, efforts: List<ReasoningEffort>, vararg tiers: ServiceTier): ModelInfo =
    ModelInfo(
        slug = OpenAiModelId(name),
        displayName = name,
        supportedReasoningLevels = efforts.map { ReasoningEffortPreset(it, it.wireName) },
        serviceTiers = tiers.map { ModelServiceTier(it.requestValue, "", "") },
    )

private fun providerEntry(
    id: String,
    label: String,
    protocol: ProviderProtocol = ProviderProtocol.ChatGptOAuth,
    capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    models: List<ModelInfo> = emptyList(),
): ProviderCatalogEntry = ProviderCatalogEntry(
    provider = ProviderSummary(
        id = id,
        label = label,
        protocol = protocol,
        capabilities = capabilities,
        compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
        updatedAt = Instant.parse("2026-12-08T00:00:00Z"),
    ),
    models = models,
    catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = models.size),
)
