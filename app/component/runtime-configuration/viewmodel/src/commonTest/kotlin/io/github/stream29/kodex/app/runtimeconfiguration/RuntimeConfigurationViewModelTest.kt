@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentturn.contract.TurnError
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

val runtimeConfigurationViewModelTest by testSuite(compartment = { TestCompartment.Concurrent }) {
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
            assertEquals(listOf("shared-model"), oauthModels.map { it.model.value })
            assertEquals(listOf(ReasoningEffort.Low, ReasoningEffort.Max), oauthModels[0].efforts)
            assertEquals(listOf(ServiceTier.Default, ServiceTier.Fast), oauthModels[0].tiers)

            // Relay provider keeps its own isolated model capabilities without inheriting current model.
            val relayModels = vm.state.value.providerOptions[1].models
            assertEquals(listOf("shared-model"), relayModels.map { it.model.value })
            assertEquals(listOf(ReasoningEffort.Medium), relayModels[0].efforts)

            val controls = vm.controls.value
            assertEquals(2, controls.size)
            val cascade = assertIs<RuntimeMenuControl.Cascade>(controls[0])
            assertEquals(RuntimeMenuControl.ProviderModelId, cascade.id)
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

    test("empty provider catalog retains applied Responses values without offering an unbound selection") {
        runTest {
            val deps = RuntimePorts()
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()
            assertTrue(vm.state.value.modelOptions.isEmpty())
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("current high", cascade.triggerLabel)
            assertFalse(cascade.enabled)
            assertTrue(cascade.roots.isEmpty())
            vm.close()
        }
    }

    test("DeepSeek uses the catalog default focus and filters unsupported efforts, tiers and extra IDs") {
        runTest {
            val deps = RuntimePorts()
            deps.providerCatalog.value = listOf(providerEntry("ds", "DeepSeek", ProviderProtocol.DeepSeekResponses,
                models = listOf(
                    info("extra", emptyList()),
                    info("deepseek-flash", listOf(ReasoningEffort.None, ReasoningEffort.Low, ReasoningEffort.High,
                        ReasoningEffort.Auto, ReasoningEffort.Max), ServiceTier.Fast).copy(defaultReasoningLevel = ReasoningEffort.High),
                )))
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            val root = assertIs<RuntimeMenuOption.Branch>(assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first()).roots.single())
            val model = assertIs<RuntimeMenuOption.Branch>(root.children().single())
            assertEquals(ReasoningEffort.High, model.initialChildKey)
            assertEquals(listOf("low", "high", "max"), model.children().map { it.label })
            val high = assertIs<RuntimeMenuOption.Branch>(model.children()[1])
            assertEquals(listOf("default"), high.children().map { it.label })
            vm.select(assertIs<RuntimeMenuOption.Leaf>(high.children().single()).selection)
            assertEquals(ModelTuple("ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High, ServiceTier.Default), deps.tuples.single())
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

    test("provider roots combine Responses and only ACP clients for the effective environment") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = (deps.runner.value as RuntimeRunnerConfiguration.Responses).copy(providerId = "empty")
            deps.providerCatalog.value = listOf(
                providerEntry("same-id", "Responses", models = listOf(info("model", listOf(ReasoningEffort.High)))),
                providerEntry("empty", "Empty"),
            )
            deps.acpClients.value = listOf(
                client("elsewhere", environmentId = "other"),
                client("same-id", defaults = mapOf("mode" to "default")),
                client("offline", online = false, options = listOf(select("model", "model", "sonnet", "opus"))),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals(RuntimeMenuControl.ProviderModelId, cascade.id)
            assertEquals(listOf("Responses", "Empty (no models)", "same-id", "offline (offline)"), cascade.roots.map { it.label })
            assertEquals(4, cascade.roots.map { it.key }.distinct().size)
            assertFalse(cascade.roots[1].enabled)
            val direct = assertIs<RuntimeMenuOption.Leaf>(cascade.roots[2])
            assertTrue(direct.enabled)
            val selection = RuntimeMenuSelection.AcpConfiguration("same-id", mapOf("mode" to "default"))
            assertEquals(selection, direct.selection)
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(direct.selection))
            assertEquals(listOf(selection), deps.acpSelections)
            assertFalse(cascade.roots[3].enabled)
            assertIs<RuntimeMenuControl.Picker>(vm.controls.value[1])

            deps.effectiveEnvironmentId.value = "other"
            runCurrent()
            assertEquals(
                listOf("Responses", "Empty (no models)", "elsewhere"),
                assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first()).roots.map { it.label },
            )
            deps.acpClients.value = emptyList()
            runCurrent()
            assertEquals(2, assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first()).roots.size)
        }
    }

    test("active ACP folds live options model first and submits one complete leaf in declared order") {
        runTest {
            val deps = RuntimePorts()
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", listOf(ReasoningEffort.None)))))
            deps.acpClients.value = listOf(
                client("claude-code", name = "Claude Code", options = listOf(select("stale", "model", "stale"))),
            )
            deps.runner.value = RuntimeRunnerConfiguration.Acp(
                clientConfigId = "claude-code",
                configOverrides = mapOf("mode" to "accept-edits", "retained" to "override"),
                configOptions = listOf(
                    select("mode", "mode", "plan", "accept-edits"),
                    AcpConfigOption(
                        id = "model-id",
                        name = "Model",
                        category = "model",
                        type = "select",
                        currentValue = "sonnet",
                        options = listOf(
                            AcpConfigChoice("sonnet", "Claude Sonnet"),
                            AcpConfigChoice("opus", "Claude Opus", "Deep reasoning"),
                        ),
                    ),
                    select("effort", "thought_level", "high", "low"),
                    select("empty", null, "ignored").copy(options = emptyList()),
                    AcpConfigOption(
                        id = "info",
                        name = "Protocol",
                        type = "text",
                        currentValue = "acp-v1",
                    ),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            assertEquals(listOf("relay"), vm.state.value.providerOptions.map { it.providerId })
            assertTrue(vm.state.value.modelOptions.isEmpty())
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("Claude Code / Claude Sonnet accept-edits high", cascade.triggerLabel)
            val root = assertIs<RuntimeMenuOption.Branch>(cascade.roots.last())
            assertTrue(root.selected)
            assertEquals("sonnet", root.initialChildKey)
            val modelBranches = root.children()
            assertEquals(listOf("Claude Sonnet", "Claude Opus"), modelBranches.map { it.label })
            assertEquals(listOf(true, false), modelBranches.map { it.selected })
            val model = assertIs<RuntimeMenuOption.Branch>(modelBranches.last())
            assertEquals("accept-edits", model.initialChildKey)
            val modeBranches = model.children()
            assertEquals(listOf("plan", "accept-edits"), modeBranches.map { it.label })
            assertTrue(modeBranches.none { it.selected })
            val mode = assertIs<RuntimeMenuOption.Branch>(modeBranches.first())
            assertEquals("high", mode.initialChildKey)
            val leaves = mode.children()
            assertEquals(listOf("high", "low"), leaves.map { it.label })
            val selection = RuntimeMenuSelection.AcpConfiguration(
                "claude-code", mapOf("model-id" to "opus", "mode" to "plan", "effort" to "low", "retained" to "override"),
            )
            assertEquals(selection, assertIs<RuntimeMenuOption.Leaf>(leaves.last()).selection)
            val activeModel = assertIs<RuntimeMenuOption.Branch>(modelBranches.first())
            val activeMode = assertIs<RuntimeMenuOption.Branch>(activeModel.children().last())
            assertTrue(activeMode.children().first().selected)
            assertEquals(
                RuntimeMenuSelection.AcpOption("effort", "low"),
                assertIs<RuntimeMenuOption.Leaf>(activeMode.children().last()).selection,
            )
            assertTrue(deps.acpSelections.isEmpty())
            val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "busy")
            deps.result = RuntimeConfigurationResult.Rejected(rejection, "busy")
            assertSame(deps.result, vm.select(selection))
            assertEquals(listOf(selection), deps.acpSelections)
            assertTrue(deps.acpUpdates.isEmpty())
            vm.close()
            assertEquals(RuntimeConfigurationResult.Closed, vm.select(selection))
            assertEquals(1, deps.acpSelections.size)
        }
    }

    test("Unselected prompts and can dispatch either cached ACP or Responses without an optimistic write") {
        runTest {
            val deps = RuntimePorts()
            deps.effectiveEnvironmentId.value = ""
            val pending = RuntimeRunnerConfiguration.Unselected("pending")
            deps.runner.value = pending
            deps.acpClients.value = listOf(
                client("wrong-host"),
                client("cached", environmentId = "pending", defaults = mapOf("mode" to "act"),
                    options = listOf(select("mode", null, "plan", "act"))),
            )
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", listOf(ReasoningEffort.None)))))
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertTrue(cascade.enabled)
            assertTrue(cascade.warning)
            assertEquals("Select provider", cascade.triggerLabel)
            assertEquals(listOf("Relay", "cached"), cascade.roots.map { it.label })
            assertTrue(cascade.roots.none { it.selected })

            val acpRoot = assertIs<RuntimeMenuOption.Branch>(cascade.roots.last())
            assertEquals("act", acpRoot.initialChildKey)
            val acp = assertIs<RuntimeMenuOption.Leaf>(acpRoot.children().first())
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(acp.selection))
            assertEquals(listOf(RuntimeMenuSelection.AcpConfiguration("cached", mapOf("mode" to "plan"))), deps.acpSelections)
            val provider = assertIs<RuntimeMenuOption.Branch>(cascade.roots.first())
            val model = assertIs<RuntimeMenuOption.Branch>(provider.children().single())
            val effort = assertIs<RuntimeMenuOption.Branch>(model.children().single())
            val tier = assertIs<RuntimeMenuOption.Leaf>(effort.children().single())
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(tier.selection))
            assertEquals(listOf(ModelTuple("relay", OpenAiModelId("gpt"), ReasoningEffort.None, ServiceTier.Default)), deps.tuples)
            assertEquals(pending, vm.state.value.runner)

            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                "relay", OpenAiModelId("gpt"), ReasoningEffort.None, ServiceTier.Default, RequestUserInputMode.NoQuestion,
            )
            runCurrent()
            val selected = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertFalse(selected.warning)
            assertTrue(selected.roots.first().selected)
            assertIs<RuntimeMenuControl.Picker>(vm.controls.value.last())
        }
    }

    test("ACP trigger distinguishes probing, failure, offline, and broken binding without hiding recovery choices") {
        runTest {
            val deps = RuntimePorts()
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", listOf(ReasoningEffort.None)))))
            deps.acpClients.value = listOf(client("agy", name = "Antigravity"))
            val runner = RuntimeRunnerConfiguration.Acp(clientConfigId = "agy")
            deps.runner.value = runner
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            assertEquals("Antigravity", vm.controls.value.single().triggerLabel)
            deps.runner.value = runner.copy(probingOptions = true)
            runCurrent()
            assertEquals("Antigravity", vm.controls.value.single().triggerLabel)
            deps.runner.value = runner.copy(probeError = "probe failed")
            runCurrent()
            assertEquals("Antigravity", vm.controls.value.single().triggerLabel)
            assertTrue(assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single()).warning)
            deps.runner.value = runner.copy(online = false)
            runCurrent()
            val offline = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("Antigravity (offline)", offline.triggerLabel)
            assertFalse(offline.roots.last().enabled)

            deps.acpClients.value = listOf(client("agy", environmentId = "other", name = "Antigravity"))
            deps.runner.value = runner.copy(unavailableReason = ExecutionUnavailableReason.AcpClientUnavailable("agy"))
            runCurrent()
            val unavailable = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("ACP agy (unavailable)", unavailable.triggerLabel)
            assertTrue(unavailable.warning)
            assertTrue(unavailable.enabled)
            assertEquals(listOf("Relay"), unavailable.roots.map { it.label })

            deps.acpClients.value = emptyList()
            deps.runner.value = runner
            runCurrent()
            val loading = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("Provider", loading.triggerLabel)
            assertFalse(loading.warning)
        }
    }

    test("a menu submission continues after the caller is cancelled and reports only the original failure") {
        runTest {
            val ports = RuntimePorts()
            val errors = mutableListOf<Throwable>()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope) { errors += it }
            val original = vm.state.value
            val originalControls = vm.controls.value
            ports.gate = CompletableDeferred()
            val menu = async { vm.submit(nextModel); CompletableDeferred<Unit>().await() }
            runCurrent()
            menu.cancel()
            assertEquals(0, ports.cancelled)
            assertEquals(original, vm.state.value)
            assertSame(originalControls, vm.controls.value)
            val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend detail")
            ports.result = RuntimeConfigurationResult.Rejected(rejection, checkNotNull(rejection.message))
            ports.gate?.complete(Unit)
            runCurrent()
            assertEquals("Backend detail", errors.single().message)
            assertEquals(1, ports.completed)
            assertSame(originalControls, vm.controls.value)

            vm.submit(RuntimeMenuSelection.RetryAcpProbe)
            runCurrent()
            assertEquals(1, ports.probeRetries)
        }
    }

    test("ACP probe diagnostics and retry are available with or without cached options") {
        val runner = RuntimeRunnerConfiguration.Acp("agy", clientName = "Antigravity", probeError = "peer disconnected")
        for (options in listOf(emptyList(), listOf(select("mode", "model", "code")))) {
            val cascade = assertIs<RuntimeMenuControl.Cascade>(projectRuntimeMenuControls(RuntimeConfigurationState(
                runner, effectiveEnvironmentId = "local", acpClients = listOf(client("agy", options = options)),
            )).single())
            val provider = assertIs<RuntimeMenuOption.Branch>(cascade.roots.single())
            val retry = assertIs<RuntimeMenuOption.Leaf>(provider.children().first())
            assertEquals(RuntimeMenuSelection.RetryAcpProbe, retry.selection)
            assertEquals("peer disconnected", retry.description)
            assertTrue(retry.enabled)
            assertFalse(cascade.triggerLabel.contains("Options unavailable"))
        }
    }

    test("replay rejections retain the backend detail and distinct headline") {
        val error = TurnError("command", "reconfigure_execution", "DIRECT_REPLAY:ContextBudgetExceeded", "Budget 42")
        assertEquals("The replay exceeds the target runner's context budget. Budget 42", error.configurationRejectionMessage())
    }

    test("ACP resolution keeps the session snapshot ahead of client defaults and cache") {
        val option = AcpConfigOption("model", "Model", category = "model", currentValue = "cached")
        val defaults = mapOf("model" to "default")
        val lastKnown = listOf(option.copy(currentValue = "last-known"))
        val live = listOf(option.copy(currentValue = "live"))
        assertEquals("override", resolveAcpOptionValue(option, mapOf("model" to "override"), defaults, lastKnown, live))
        assertEquals("live", resolveAcpOptionValue(option, emptyMap(), defaults, lastKnown, live))
        assertEquals("last-known", resolveAcpOptionValue(option, emptyMap(), defaults, lastKnown, emptyList()))
        assertEquals("default", resolveAcpOptionValue(option, emptyMap(), defaults, emptyList(), emptyList()))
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
            assertEquals("deleted-provider (unavailable) / gpt-5.4 high", cascade.triggerLabel)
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

    test("exposes Auto for persistent-capable models while excluding unknown custom reasoning efforts") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "p-oauth",
                model = OpenAiModelId("gpt-6.3-astra"),
                reasoning = ReasoningEffort.Medium,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            )
            deps.providerCatalog.value = listOf(
                providerEntry(
                    id = "p-oauth",
                    label = "ChatGPT Plus",
                    protocol = ProviderProtocol.ChatGptOAuth,
                    capabilities = setOf(ProviderCapability.Llm),
                    models = listOf(
                        info(
                            "gpt-6.3-astra",
                            listOf(
                                ReasoningEffort.Low,
                                ReasoningEffort.Medium,
                                ReasoningEffort.High,
                                ReasoningEffort.XHigh,
                                ReasoningEffort.Max,
                                ReasoningEffort.Auto,
                                ReasoningEffort.Custom("future-mode"),
                            ),
                            ServiceTier.Fast,
                        ),
                    ),
                ),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()

            val projected = vm.state.value.modelOptions.single()
            assertEquals(
                listOf(
                    ReasoningEffort.Low,
                    ReasoningEffort.Medium,
                    ReasoningEffort.High,
                    ReasoningEffort.XHigh,
                    ReasoningEffort.Max,
                    ReasoningEffort.Auto,
                ),
                projected.efforts,
            )
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            val modelBranch = assertIs<RuntimeMenuOption.Branch>(
                assertIs<RuntimeMenuOption.Branch>(cascade.roots.single()).children().single(),
            )
            assertEquals(listOf("low", "medium", "high", "xhigh", "max", "auto"), modelBranch.children().map { it.label })
            vm.close()
        }
    }

    test("label formatting omits only default tier, preserves custom effort, and adapts picker options") {
        val model = OpenAiModelId("gpt-5.6-sol")
        assertEquals("gpt-5.6-sol max", formatResponsesTriggerLabel(null, false, model, ReasoningEffort.Max, ServiceTier.Default))
        assertEquals("gpt-5.6-sol max fast", formatResponsesTriggerLabel("Relay", false, model, ReasoningEffort.Max, ServiceTier.Fast))
        assertEquals("Relay / gpt-5.6-sol custom flex", formatResponsesTriggerLabel("Relay", true, model, ReasoningEffort.Custom("custom"), ServiceTier.Flex))
        assertEquals("gpt-5.6-sol max ultrafast", formatResponsesTriggerLabel("   ", true, model, ReasoningEffort.Max, ServiceTier.Ultrafast))
        assertEquals(
            "deleted (unavailable) / gpt-5.6-sol max fast",
            formatResponsesTriggerLabel(
                "Relay",
                true,
                model,
                ReasoningEffort.Max,
                ServiceTier.Fast,
                ExecutionUnavailableReason.ProviderUnavailable("deleted"),
            ),
        )
        assertEquals("ask user", formatRequestUserInputModeLabel(RequestUserInputMode.AskUser))
        assertEquals("no question", formatRequestUserInputModeLabel(RequestUserInputMode.NoQuestion))
        val picker = RuntimeMenuControl.Picker(
            id = "questions_mode",
            fieldLabel = "Questions",
            triggerLabel = "ask user",
            choices = listOf(
                RuntimePickerChoice("AskUser", "ask user", true, RuntimeMenuSelection.QuestionsMode(RequestUserInputMode.AskUser)),
                RuntimePickerChoice("NoQuestion", "no question", false, RuntimeMenuSelection.QuestionsMode(RequestUserInputMode.NoQuestion), description = "Silent"),
            ),
        )
        val leaves = picker.toMenuOptions()
        assertEquals(listOf("ask user", "no question"), leaves.map { it.label })
        assertEquals(listOf(true, false), leaves.map { it.selected })
        assertEquals(listOf(null, "Silent"), leaves.map { it.description })
    }

    test("cascade evaluates descendants lazily, tracks selected initialChildKey, and keeps Ultrafast name-only") {
        var effortReads = 0
        var tierReads = 0
        val efforts = object : AbstractList<ReasoningEffort>() {
            private val values = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.Max)
            override val size = values.size
            override fun get(index: Int): ReasoningEffort {
                effortReads++
                return values[index]
            }
        }
        val tiers = object : AbstractList<ServiceTier>() {
            override val size = ServiceTier.entries.size
            override fun get(index: Int): ServiceTier {
                tierReads++
                return ServiceTier.entries[index]
            }
        }
        val runner = RuntimeRunnerConfiguration.Responses(
            providerId = "default",
            model = OpenAiModelId("model1"),
            reasoning = ReasoningEffort.Max,
            tier = ServiceTier.Fast,
            requestUserInputMode = RequestUserInputMode.AskUser,
        )
        val models = List(1_000) { RuntimeConfigurationModelOption(OpenAiModelId("model$it"), efforts, tiers) }
        val state = RuntimeConfigurationState(
            runner = runner,
            providerOptions = listOf(RuntimeConfigurationProviderOption("default", "Default", ProviderProtocol.CodexApi, models)),
            modelOptions = models,
        )
        val cascade = assertIs<RuntimeMenuControl.Cascade>(projectRuntimeMenuControls(state).first())
        val providerRoot = assertIs<RuntimeMenuOption.Branch>(cascade.roots.single())
        assertEquals(OpenAiModelId("model1"), providerRoot.initialChildKey)
        val modelBranches = providerRoot.children()
        assertEquals(1_000, modelBranches.size)
        assertTrue(effortReads < 1_010)
        assertEquals(0, tierReads)

        val selectedModel = assertIs<RuntimeMenuOption.Branch>(modelBranches[1])
        assertTrue(selectedModel.selected)
        assertEquals(ReasoningEffort.Max, selectedModel.initialChildKey)
        val selectedEffort = assertIs<RuntimeMenuOption.Branch>(selectedModel.children().last())
        assertTrue(selectedEffort.selected)
        assertEquals(ServiceTier.Fast, selectedEffort.initialChildKey)

        val lastModel = assertIs<RuntimeMenuOption.Branch>(modelBranches.last())
        assertEquals(ReasoningEffort.Low, lastModel.initialChildKey)
        val tierReadsBeforeLastModel = tierReads
        val effortBranches = lastModel.children()
        val tierReadsBeforeOpen = tierReads
        assertEquals(effortBranches.size, tierReadsBeforeOpen - tierReadsBeforeLastModel)
        val tierLeaves = assertIs<RuntimeMenuOption.Branch>(effortBranches.first()).children()
        assertEquals(tierReadsBeforeOpen + ServiceTier.entries.size, tierReads)
        val ultrafastLeaf = assertIs<RuntimeMenuOption.Leaf>(tierLeaves.last())
        assertEquals("ultrafast", ultrafastLeaf.label)
        assertNull(ultrafastLeaf.description)
        assertEquals(
            RuntimeMenuSelection.ResponsesModel("default", OpenAiModelId("model999"), ReasoningEffort.Low, ServiceTier.Ultrafast),
            ultrafastLeaf.selection,
        )
        assertTrue(projectRuntimeMenuControls(state.copy(closed = true)).isEmpty())
    }

    test("missing model remains display-only and empty effort list disables provider") {
        runTest {
            val deps = RuntimePorts()
            val custom = ReasoningEffort.Custom("provider-effort")
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "default-provider",
                model = OpenAiModelId("missing"),
                reasoning = custom,
                tier = ServiceTier.Flex,
                requestUserInputMode = RequestUserInputMode.AskUser,
            )
            deps.providerCatalog.value = listOf(
                providerEntry("default-provider", "Default", models = listOf(info("other", emptyList()))),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()

            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("missing provider-effort flex", cascade.triggerLabel)
            val provider = assertIs<RuntimeMenuOption.Branch>(cascade.roots.single())
            assertFalse(provider.enabled)
            assertTrue(provider.children().isEmpty())
            assertTrue(deps.tuples.isEmpty())
            assertEquals(ServiceTier.Flex, vm.state.value.responsesConfiguration?.tier)
            vm.close()
        }
    }

    test("submit reports rejected and unexpected failures once, ignores cancellation, and stops after close") {
        runTest {
            val ports = RuntimePorts()
            val errors = mutableListOf<Throwable>()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope) { errors += it }
            val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Backend busy")
            ports.result = RuntimeConfigurationResult.Rejected(rejection, "Backend busy")
            vm.submit(nextModel)
            runCurrent()
            assertEquals(listOf("Backend busy"), errors.map { it.message })

            val unexpected = IllegalArgumentException("Unexpected failure")
            ports.failure = unexpected
            vm.submit(nextModel)
            runCurrent()
            assertEquals(2, errors.size)
            assertEquals(unexpected.message, assertIs<IllegalArgumentException>(errors.last()).message)

            ports.failure = CancellationException("cancelled")
            vm.submit(nextModel)
            runCurrent()
            assertEquals(2, errors.size)

            ports.failure = null
            ports.result = RuntimeConfigurationResult.Applied
            vm.submit(nextModel)
            runCurrent()
            assertEquals(2, errors.size)
            assertEquals(2, ports.tuples.size)

            ports.gate = CompletableDeferred()
            ports.result = RuntimeConfigurationResult.Rejected(rejection, "Late rejection")
            vm.submit(nextModel)
            runCurrent()
            vm.close()
            ports.gate?.complete(Unit)
            runCurrent()
            assertEquals(2, errors.size)

            vm.submit(nextModel)
            runCurrent()
            assertEquals(3, ports.tuples.size)
        }
    }

    test("catalog capability updates refresh projected controls live without invoking ports") {
        runTest {
            val deps = RuntimePorts()
            deps.runner.value = RuntimeRunnerConfiguration.Responses(
                providerId = "p-1",
                model = OpenAiModelId("test-model"),
                reasoning = ReasoningEffort.Max,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            )
            deps.providerCatalog.value = listOf(
                providerEntry("p-1", "Default", models = listOf(info("test-model", listOf(ReasoningEffort.Max)))),
            )
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            runCurrent()

            deps.providerCatalog.value = listOf(
                providerEntry("p-1", "Default", models = listOf(info("test-model", listOf(ReasoningEffort.Low, ReasoningEffort.High), ServiceTier.Fast))),
            )
            runCurrent()
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            val modelBranch = assertIs<RuntimeMenuOption.Branch>(
                assertIs<RuntimeMenuOption.Branch>(cascade.roots.single()).children().single(),
            )
            assertEquals(listOf("low", "high"), modelBranch.children().map { it.label })
            assertEquals(listOf("default", "fast"), assertIs<RuntimeMenuOption.Branch>(modelBranch.children().first()).children().map { it.label })
            assertTrue(deps.tuples.isEmpty())
            assertEquals(ReasoningEffort.Max, vm.state.value.responsesConfiguration?.reasoning)
            vm.close()
        }
    }

    test("configuration rejection messages cover all variants and avoid duplicating matching TurnError headlines") {
        ReconfigureAgentExecutionRejection.entries.forEach { reason ->
            assertTrue(reason.configurationMessage().isNotBlank(), reason.name)
        }
        val duplicate = TurnError(
            "command", "reconfigure_execution", "CANCELLED", "The configuration change was cancelled.",
        )
        assertEquals("The configuration change was cancelled.", duplicate.configurationRejectionMessage())
        val blankDetail = TurnError("command", "reconfigure_execution", "StaleEpoch", "")
        assertEquals(ReconfigureAgentExecutionRejection.BaselineMismatch.configurationMessage(), blankDetail.configurationRejectionMessage())
        val unknownBlank = TurnError("command", "reconfigure_execution", "CUSTOM_CODE", "")
        assertEquals("Configuration change rejected (CUSTOM_CODE).", unknownBlank.configurationRejectionMessage())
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
    override val effectiveEnvironmentId = MutableStateFlow("local")
    override val acpClients = MutableStateFlow(emptyList<AcpClientConfig>())
    val tuples = mutableListOf<ModelTuple>()
    val modes = mutableListOf<RequestUserInputMode>()
    val acpUpdates = mutableListOf<Pair<String, String>>()
    val acpSelections = mutableListOf<RuntimeMenuSelection.AcpConfiguration>()
    var gate: CompletableDeferred<Unit>? = null
    var failure: Throwable? = null
    var result: RuntimeConfigurationResult = RuntimeConfigurationResult.Applied
    var cancelled = 0
    var completed = 0
    var probeRetries = 0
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

    override fun retryAcpProbe() {
        probeRetries++
    }

    override suspend fun selectAcpConfiguration(
        clientConfigId: String,
        configOverrides: Map<String, String>,
    ): RuntimeConfigurationResult {
        failure?.let { throw it }
        acpSelections += RuntimeMenuSelection.AcpConfiguration(clientConfigId, configOverrides)
        waitForReceipt()
        return result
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

private val nextModel = RuntimeMenuSelection.ResponsesModel(
    "target-provider", OpenAiModelId("next"), ReasoningEffort.High, ServiceTier.Default,
)

private fun Throwable.originalFailure(): Throwable = generateSequence(this) { it.cause }.last()

private fun client(
    id: String,
    environmentId: String = "local",
    name: String = id,
    online: Boolean = true,
    defaults: Map<String, String> = emptyMap(),
    options: List<AcpConfigOption> = emptyList(),
): AcpClientConfig = AcpClientConfig(
    id = id, name = name, environmentId = environmentId, command = id, online = online,
    defaults = defaults, cachedConfigOptions = options, updatedAt = Instant.parse("2026-12-08T00:00:00Z"),
)

private fun select(id: String, category: String?, vararg values: String): AcpConfigOption = AcpConfigOption(
    id = id, name = id, category = category, currentValue = values.first(),
    options = values.map { AcpConfigChoice(it, it) },
)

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
    baseModels = models,
    catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = models.size),
)
