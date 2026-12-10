@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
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
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
                val state = vm.state.value
                assertEquals(original, state.copy(configurationDraft = null, configurationFeedback = null))
                assertEquals(selection, state.configurationDraft?.selection)
                assertEquals(result.message, state.configurationFeedback)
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
            assertEquals(
                RuntimeConfigurationModelOption(
                    OpenAiModelId("current"), listOf(ReasoningEffort.High), listOf(ServiceTier.Default),
                ),
                vm.state.value.modelOptions.single(),
            )
            val cascade = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.first())
            assertEquals("current high", cascade.triggerLabel)
            assertFalse(cascade.enabled)
            assertTrue(cascade.roots.isEmpty())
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
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", emptyList()))))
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
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", emptyList()))))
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
            deps.providerCatalog.value = listOf(providerEntry("relay", "Relay", models = listOf(info("gpt", emptyList()))))
            deps.acpClients.value = listOf(client("agy", name = "Antigravity"))
            val runner = RuntimeRunnerConfiguration.Acp(clientConfigId = "agy")
            deps.runner.value = runner
            val vm = createRuntimeConfigurationViewModel(deps, backgroundScope)
            assertEquals("Antigravity", vm.controls.value.single().triggerLabel)
            deps.runner.value = runner.copy(probingOptions = true)
            runCurrent()
            assertEquals("Antigravity (Loading options…)", vm.controls.value.single().triggerLabel)
            deps.runner.value = runner.copy(probeError = "probe failed")
            runCurrent()
            assertEquals("Antigravity (Options unavailable)", vm.controls.value.single().triggerLabel)
            deps.runner.value = runner.copy(online = false)
            runCurrent()
            val offline = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("Antigravity (offline)", offline.triggerLabel)
            assertFalse(offline.roots.last().enabled)

            deps.acpClients.value = listOf(client("agy", environmentId = "other", name = "Antigravity"))
            deps.runner.value = runner
            runCurrent()
            val unavailable = assertIs<RuntimeMenuControl.Cascade>(vm.controls.value.single())
            assertEquals("Antigravity (unavailable)", unavailable.triggerLabel)
            assertTrue(unavailable.warning)
            assertTrue(unavailable.enabled)
            assertEquals(listOf("Relay"), unavailable.roots.map { it.label })
        }
    }

    test("pending feedback follows the queue and local receipt rather than overriding the applied runner") {
        runTest {
            val ports = RuntimePorts()
            val runner = ports.runner.value
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)
            ports.gate = CompletableDeferred()
            val write = async { vm.updateModelConfiguration(null, OpenAiModelId("next"), ReasoningEffort.High, ServiceTier.Default) }
            runCurrent()
            assertEquals("Applying configuration…", vm.state.value.pendingConfigurationLabel)
            assertEquals(runner, vm.state.value.runner)
            ports.controlsSnapshot.value = ControlsSnapshot(1, listOf(configurationControl("external")))
            runCurrent()
            assertEquals("Queued for a safe point…", vm.state.value.pendingConfigurationLabel)
            ports.gate?.complete(Unit)
            assertEquals(RuntimeConfigurationResult.Applied, write.await())
            assertEquals("Queued for a safe point…", vm.state.value.pendingConfigurationLabel)
            ports.controlsSnapshot.value = ControlsSnapshot(2, listOf(TurnControl.Compact("compact", null)))
            runCurrent()
            assertNull(vm.state.value.pendingConfigurationLabel)
        }
    }

    test("a queued switch clears the draft only when the persisted tuple reaches the target") {
        runTest {
            val ports = QueuedRuntimePorts()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)
            val write = async { vm.select(nextModel) }
            runCurrent()
            val commandId = ports.submissions.single().commandId
            assertEquals(RuntimeConfigurationDraft(commandId, nextModel), vm.state.value.configurationDraft)
            assertEquals("Queued for a safe point…", vm.state.value.pendingConfigurationLabel)
            assertFalse(write.isCompleted)

            ports.dequeue()
            ports.updateAppliedModel(nextModel.copy(tier = ServiceTier.Fast))
            runCurrent()
            assertFalse(vm.state.value.executionConfigurationQueued)
            assertFalse(write.isCompleted)
            ports.updateAppliedModel()
            assertEquals(RuntimeConfigurationResult.Applied, write.await())
            assertEquals(nextModel.model, vm.state.value.responsesConfiguration?.model)
            assertNull(vm.state.value.configurationDraft)
            assertNull(vm.state.value.pendingConfigurationLabel)
            assertEquals("Configuration applied.", vm.state.value.configurationFeedback)
            assertTrue(vm.controls.value.first().triggerLabel.endsWith("(Configuration applied.)"))
        }
    }

    test("a matching live TurnError received before admission preserves the exact draft") {
        runTest {
            val ports = QueuedRuntimePorts()
            ports.admissionGate = CompletableDeferred()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)
            val write = async { vm.select(nextModel) }
            runCurrent()
            val draft = ports.submissions.single()
            assertTrue(vm.state.value.executionConfigurationQueued)
            ports.dequeue()
            val error = TurnError(draft.commandId, "reconfigure_execution", "PROVIDER_UNAVAILABLE", "Provider no longer available.")
            ports.turnErrors.emit(error.copy(commandId = "another-command"))
            ports.turnErrors.emit(error)
            assertFalse(write.isCompleted)
            ports.admissionGate!!.complete(Unit)
            assertEquals(RuntimeConfigurationResult.TurnRejected(error), write.await())
            assertEquals(draft, vm.state.value.configurationDraft)
            assertEquals(error.message, vm.state.value.configurationFeedback)
            assertNull(vm.state.value.pendingConfigurationLabel)
        }
    }

    test("a fast dequeue without matching rejection or progress reports outcome unknown even with other queued controls") {
        runTest {
            val ports = QueuedRuntimePorts()
            ports.admissionGate = CompletableDeferred()
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)
            val write = async { vm.select(nextModel) }
            runCurrent()
            val draft = ports.submissions.single()
            ports.controlsSnapshot.value = ControlsSnapshot(3, listOf(configurationControl("another-command")))
            ports.turnErrors.emit(TurnError("another-command", "reconfigure_execution", "FAILURE", "Unrelated"))
            ports.admissionGate!!.complete(Unit)
            assertEquals(RuntimeConfigurationResult.OutcomeUnknown(draft.commandId), write.await())
            assertEquals(draft, vm.state.value.configurationDraft)
            assertEquals("Configuration outcome unknown. Check the current configuration.", vm.state.value.configurationFeedback)
            assertTrue(vm.state.value.executionConfigurationQueued)
            assertEquals("Queued for a safe point…", vm.state.value.pendingConfigurationLabel)
            assertTrue(vm.controls.value.first().triggerLabel.contains("outcome unknown"))
            assertEquals(1, ports.submissions.size)
        }
    }

    test("reconnect reconciles against fresh live ACP options, not stale or cached values") {
        runTest {
            val ports = QueuedRuntimePorts()
            val option = AcpConfigOption("model", "Model", currentValue = "target")
            val initial = RuntimeRunnerConfiguration.Acp(
                clientConfigId = "agy",
                configOptions = listOf(option.copy(currentValue = "old")),
                lastKnownConfigOptions = listOf(option),
            )
            ports.runner.value = initial
            ports.appliedRunner.value = initial
            val vm = createRuntimeConfigurationViewModel(ports, backgroundScope)
            val write = async { vm.select(RuntimeMenuSelection.AcpOption(option.id, option.currentValue)) }
            runCurrent()
            assertTrue(vm.state.value.executionConfigurationQueued)
            assertFalse(write.isCompleted)

            ports.controlsSnapshot.value = null
            ports.appliedRunner.value = null
            advanceTimeBy(10_000)
            runCurrent()
            assertFalse(write.isCompleted)
            assertFalse(vm.state.value.executionConfigurationQueued)
            ports.dequeue()
            val refreshed = initial.copy(configOptions = listOf(option))
            ports.runner.value = refreshed
            ports.appliedRunner.value = refreshed
            assertEquals(RuntimeConfigurationResult.Applied, write.await())
            assertEquals(refreshed, vm.state.value.runner)
            assertNull(vm.state.value.configurationDraft)
            assertEquals("Configuration applied.", vm.state.value.configurationFeedback)
            assertFalse(vm.state.value.executionConfigurationQueued)
        }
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

private open class RuntimePorts : RuntimeConfigurationDependencies, AutoCloseable {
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
    override val controlsSnapshot = MutableStateFlow<ControlsSnapshot?>(ControlsSnapshot(0, emptyList()))
    val tuples = mutableListOf<ModelTuple>()
    val modes = mutableListOf<RequestUserInputMode>()
    val acpUpdates = mutableListOf<Pair<String, String>>()
    val acpSelections = mutableListOf<RuntimeMenuSelection.AcpConfiguration>()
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

private fun configurationControl(commandId: String): TurnControl =
    TurnControl.ReconfigureExecution(commandId, null, ExecutionConfigurationIntent.Patch.Model(nextModel.model))

private class QueuedRuntimePorts : RuntimePorts() {
    override val appliedRunner = MutableStateFlow<RuntimeRunnerConfiguration?>(runner.value)
    override val turnErrors = MutableSharedFlow<TurnError>()
    val submissions = mutableListOf<RuntimeConfigurationDraft>()
    var admissionGate: CompletableDeferred<Unit>? = null

    override suspend fun submitConfiguration(
        commandId: String,
        selection: RuntimeMenuSelection,
    ): RuntimeConfigurationSubmission {
        submissions += RuntimeConfigurationDraft(commandId, selection)
        controlsSnapshot.value = ControlsSnapshot(1, listOf(configurationControl(commandId)))
        admissionGate?.await()
        return RuntimeConfigurationSubmission.Accepted(TurnControlAccepted(commandId))
    }

    fun dequeue() {
        controlsSnapshot.value = ControlsSnapshot(2, emptyList())
    }

    fun updateAppliedModel(selection: RuntimeMenuSelection.ResponsesModel = nextModel) {
        val updated = (runner.value as RuntimeRunnerConfiguration.Responses).copy(
            providerId = selection.providerId,
            model = selection.model,
            reasoning = selection.effort,
            tier = selection.tier,
        )
        runner.value = updated
        appliedRunner.value = updated
    }
}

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
    models = models,
    catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = models.size),
)
