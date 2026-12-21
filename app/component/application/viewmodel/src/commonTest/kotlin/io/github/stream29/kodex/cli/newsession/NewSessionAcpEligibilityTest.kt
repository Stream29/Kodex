package io.github.stream29.kodex.cli.newsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.SelectProviderToSend
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.GeminiDefaultModel
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val newSessionAcpEligibilityTest by testSuite {
    test("distinguishes unloaded null catalog from loaded empty catalog and clears stale clients on refresh failure") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val env1 = envDescriptor("env-1", EnvironmentStatus.Online)
            val draft = InMemoryDraftPort(
                initialSettings = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-1")),
                ),
                initialEnvironments = listOf(env1),
            )
            val initialLoadGate = CompletableDeferred<List<AcpClientConfig>>()
            val secondLoadGate = CompletableDeferred<List<AcpClientConfig>>()
            val thirdLoadGate = CompletableDeferred<List<AcpClientConfig>>()
            var loadAttempt = 0
            val acpPort = InMemoryAcpClientsPort(
                listHandler = {
                    when (++loadAttempt) {
                        1 -> initialLoadGate.await()
                        2 -> secondLoadGate.await()
                        else -> thirdLoadGate.await()
                    }
                },
            )
            val vm = createTestViewModel(scope, draft, acpPort)
            try {
                // While clients == null (unloaded): runner does not falsely claim AcpClientUnavailable,
                // yet submission stays fail-closed until the catalog is loaded.
                val unloadedRunner = assertIs<RuntimeRunnerConfiguration.Acp>(vm.runtimeConfiguration.state.value.runner)
                assertNull(unloadedRunner.unavailableReason)
                assertTrue(unloadedRunner.online)
                assertEquals(emptyList(), vm.runtimeConfiguration.state.value.acpClients)
                assertEquals(
                    "The selected ACP provider is offline or unavailable. $SelectProviderToSend",
                    vm.submissionBlock.value,
                )
                assertNull(vm.submit(1L))
                assertEquals(false, draft.submitChecks.last().allowed)

                // Loaded empty catalog (emptyList()) transitions to explicit AcpClientUnavailable + online = false.
                initialLoadGate.complete(emptyList())
                val emptyState = vm.runtimeConfiguration.state.first {
                    (it.runner as? RuntimeRunnerConfiguration.Acp)?.unavailableReason != null
                }
                val emptyRunner = assertIs<RuntimeRunnerConfiguration.Acp>(emptyState.runner)
                assertEquals(ExecutionUnavailableReason.AcpClientUnavailable("acp-1"), emptyRunner.unavailableReason)
                assertFalse(emptyRunner.online)
                assertEquals(
                    "The selected ACP provider is offline or unavailable. $SelectProviderToSend",
                    vm.submissionBlock.value,
                )

                // Refresh succeeds with an online client matching env-1.
                vm.refreshAcpClients()
                secondLoadGate.complete(
                    listOf(
                        acpClient(
                            id = "acp-1",
                            name = "ACP One",
                            environmentId = "env-1",
                            online = true,
                            cachedConfigOptions = listOf(sampleOption()),
                        ),
                    ),
                )
                val readyState = vm.runtimeConfiguration.state.first { state ->
                    val runner = state.runner as? RuntimeRunnerConfiguration.Acp
                    runner != null && runner.online && runner.unavailableReason == null && runner.clientName == "ACP One"
                }
                assertEquals(1, readyState.acpClients.size)
                assertTrue(readyState.acpClients.single().online)
                assertNull(vm.submissionBlock.first { it == null })
                assertNotNull(vm.submit(2L))
                assertEquals(true, draft.submitChecks.last().allowed)

                // Failed refresh clears clients to emptyList() rather than retaining stale clients or reverting to null.
                vm.refreshAcpClients()
                thirdLoadGate.completeExceptionally(IllegalStateException("backend timeout"))
                val failedState = vm.runtimeConfiguration.state.first { state ->
                    (state.runner as? RuntimeRunnerConfiguration.Acp)?.unavailableReason != null
                }
                val failedRunner = assertIs<RuntimeRunnerConfiguration.Acp>(failedState.runner)
                assertEquals(ExecutionUnavailableReason.AcpClientUnavailable("acp-1"), failedRunner.unavailableReason)
                assertFalse(failedRunner.online)
                assertEquals(emptyList(), failedState.acpClients)
                assertEquals(
                    "The selected ACP provider is offline or unavailable. $SelectProviderToSend",
                    vm.submissionBlock.first { it != null },
                )
                val failure = acpPort.firstFailure.await()
                assertTrue(failure.message?.contains("Could not load ACP clients:") == true)
                assertNull(vm.submit(3L))
                assertEquals(false, draft.submitChecks.last().allowed)
            } finally {
                vm.close()
            }
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("rejects selectAcpConfiguration and submit when host goes offline, revoked, missing, or mismatched after menu opens") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val env1Online = envDescriptor("env-1", EnvironmentStatus.Online)
            val env2Online = envDescriptor("env-2", EnvironmentStatus.Online)
            val draft = InMemoryDraftPort(
                initialSettings = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Unselected,
                ),
                initialEnvironments = listOf(env1Online, env2Online),
            )
            var currentCatalog = listOf(
                acpClient("acp-1", "ACP One", "env-1", online = true, cachedConfigOptions = listOf(sampleOption())),
                acpClient("acp-2", "ACP Two", "env-2", online = true, cachedConfigOptions = listOf(sampleOption())),
            )
            val acpPort = InMemoryAcpClientsPort(listHandler = { currentCatalog })
            val vm = createTestViewModel(scope, draft, acpPort)
            try {
                // Wait until catalog is projected and provider menu exposes acp-1 as enabled for env-1.
                vm.runtimeConfiguration.state.first { it.acpClients.size == 2 }
                val providerMenu = vm.runtimeConfiguration.controls.first { controls ->
                    controls.any { it.id == RuntimeMenuControl.ProviderModelId && it is RuntimeMenuControl.Cascade && it.roots.isNotEmpty() }
                }.first { it.id == RuntimeMenuControl.ProviderModelId } as RuntimeMenuControl.Cascade

                val acp1MenuRoot = assertIs<RuntimeMenuOption.Branch>(providerMenu.roots.single())
                assertTrue(acp1MenuRoot.enabled)
                val staleMenuLeaf = assertIs<RuntimeMenuOption.Leaf>(acp1MenuRoot.children().first())
                val staleMenuSelection = assertIs<RuntimeMenuSelection.AcpConfiguration>(staleMenuLeaf.selection)
                assertEquals("acp-1", staleMenuSelection.clientConfigId)

                // Host env-1 goes Offline while menu is already open -> stale selection is rejected and draft is untouched.
                draft.environments.value = listOf(
                    envDescriptor("env-1", EnvironmentStatus.Offline),
                    env2Online,
                )
                val offlineState = vm.runtimeConfiguration.state.first { state ->
                    state.acpClients.first { it.id == "acp-1" }.online == false
                }
                assertEquals(2, offlineState.acpClients.size)
                assertFalse(offlineState.acpClients.first { it.id == "acp-1" }.online)
                assertTrue(offlineState.acpClients.first { it.id == "acp-2" }.online)

                val selectFailure = assertFailsWith<IllegalStateException> {
                    vm.runtimeConfiguration.select(staleMenuSelection)
                }
                assertEquals("Select an online ACP provider for this workspace.", selectFailure.message)
                assertTrue(draft.selectedProviders.isEmpty())

                // Bring env-1 back Online -> selecting acp-1 succeeds, while selecting env-2's acp-2 is still rejected.
                draft.environments.value = listOf(env1Online, env2Online)
                vm.runtimeConfiguration.state.first { state ->
                    state.acpClients.first { it.id == "acp-1" }.online
                }
                val crossEnvFailure = assertFailsWith<IllegalStateException> {
                    vm.runtimeConfiguration.select(RuntimeMenuSelection.AcpConfiguration("acp-2", emptyMap()))
                }
                assertEquals("Select an online ACP provider for this workspace.", crossEnvFailure.message)

                val applied = vm.runtimeConfiguration.select(staleMenuSelection)
                assertEquals(RuntimeConfigurationResult.Applied, applied)
                assertEquals(1, draft.selectedProviders.size)
                assertNull(vm.submissionBlock.first { it == null })
                assertNotNull(vm.submit(1L))
                assertEquals(true, draft.submitChecks.last().allowed)

                // After acp-1 is selected, host transitions to Offline -> submit rejects while retaining catalog entry.
                draft.environments.value = listOf(envDescriptor("env-1", EnvironmentStatus.Offline), env2Online)
                val offlineRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        (it.runner as? RuntimeRunnerConfiguration.Acp)?.online == false
                    }.runner,
                )
                assertNull(offlineRunner.unavailableReason)
                val expectedAcpBlock = "The selected ACP provider is offline or unavailable. $SelectProviderToSend"
                assertEquals(expectedAcpBlock, vm.submissionBlock.first { it == expectedAcpBlock })
                repeat(4) { yield() }
                assertEquals(expectedAcpBlock, vm.submissionBlock.value)
                assertNull(vm.submit(2L))
                assertEquals(false, draft.submitChecks.last().allowed)

                // Host Revoked -> submit rejects.
                draft.environments.value = listOf(envDescriptor("env-1", EnvironmentStatus.Revoked), env2Online)
                assertNull(vm.submit(3L))
                assertEquals(false, draft.submitChecks.last().allowed)

                // Host missing from directory -> submit rejects.
                draft.environments.value = listOf(env2Online)
                assertNull(vm.submit(4L))
                assertEquals(false, draft.submitChecks.last().allowed)

                // Host Online again, wait until acp-1 recovers online, then client itself becomes offline -> submit rejects.
                draft.environments.value = listOf(env1Online, env2Online)
                vm.runtimeConfiguration.state.first { state ->
                    state.acpClients.first { it.id == "acp-1" }.online
                }
                currentCatalog = listOf(
                    acpClient("acp-1", "ACP One", "env-1", online = false, cachedConfigOptions = listOf(sampleOption())),
                    acpClient("acp-2", "ACP Two", "env-2", online = true, cachedConfigOptions = listOf(sampleOption())),
                )
                vm.refreshAcpClients()
                vm.runtimeConfiguration.state.first { state ->
                    state.acpClients.first { it.id == "acp-1" }.online == false
                }
                assertNull(vm.submit(5L))
                assertEquals(false, draft.submitChecks.last().allowed)
            } finally {
                vm.close()
            }
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("preserves submissionBlock disable reason priority order across providers and workspace states") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val env1Online = envDescriptor("env-1", EnvironmentStatus.Online)
            val env1Offline = envDescriptor("env-1", EnvironmentStatus.Offline)
            val responsesEntry = providerCatalogEntry("resp-1", ProviderProtocol.CodexApi)
            val geminiEntry = providerCatalogEntry("gem-1", ProviderProtocol.GeminiInteractions)
            val draft = InMemoryDraftPort(
                initialSettings = NewSessionDraftSettings(
                    cwd = null,
                    providerSelection = DraftProviderSelection.Unselected,
                ),
                initialEnvironments = emptyList(),
                initialCatalog = listOf(responsesEntry, geminiEntry),
            )
            val acpPort = InMemoryAcpClientsPort(
                listHandler = {
                    listOf(
                        acpClient("acp-1", "ACP One", "env-1", online = true, cachedConfigOptions = listOf(sampleOption())),
                    )
                },
            )
            val vm = createTestViewModel(scope, draft, acpPort)
            try {
                vm.runtimeConfiguration.state.first { it.acpClients.size == 1 }

                // 1. Unselected provider has highest priority, even before cwd == null.
                assertEquals(SelectProviderToSend, vm.submissionBlock.first { it == SelectProviderToSend })

                // 2. Missing cwd blocks any selected provider.
                draft.settings.value = NewSessionDraftSettings(
                    cwd = null,
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-1")),
                )
                assertEquals(
                    "Select an online workspace to send.",
                    vm.submissionBlock.first { it == "Select an online workspace to send." },
                )

                // 3. Unavailable Responses provider takes priority over offline workspace.
                draft.environments.value = listOf(env1Offline)
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(
                        AgentProviderSelection.Responses(
                            providerId = "missing-resp",
                            model = OpenAiModelId("gpt-5"),
                            reasoningEffort = ReasoningEffort.Medium,
                            serviceTier = ServiceTier.Default,
                        ),
                    ),
                )
                assertEquals(
                    "No matching Responses provider is available. $SelectProviderToSend",
                    vm.submissionBlock.first { it == "No matching Responses provider is available. $SelectProviderToSend" },
                )

                // 4. Available Responses provider still blocked by offline workspace, then allowed when online.
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(
                        AgentProviderSelection.Responses(
                            providerId = "resp-1",
                            model = responsesEntry.baseModels.first().slug,
                            reasoningEffort = ReasoningEffort.Medium,
                            serviceTier = ServiceTier.Default,
                        ),
                    ),
                )
                assertEquals(
                    "Select an online workspace to send.",
                    vm.submissionBlock.first { it == "Select an online workspace to send." },
                )
                draft.environments.value = listOf(env1Online)
                assertNull(vm.submissionBlock.first { it == null })

                // 5. Unavailable Gemini provider takes priority over offline workspace; available Gemini checks workspace online.
                draft.environments.value = listOf(env1Offline)
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(
                        AgentProviderConfig.Gemini("missing-gem", GeminiDefaultModel),
                    ),
                )
                assertEquals(
                    "The selected Gemini provider or model is unavailable. $SelectProviderToSend",
                    vm.submissionBlock.first { it == "The selected Gemini provider or model is unavailable. $SelectProviderToSend" },
                )
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(
                        AgentProviderConfig.Gemini("gem-1", GeminiDefaultModel),
                    ),
                )
                assertEquals(
                    "Select an online workspace to send.",
                    vm.submissionBlock.first { it == "Select an online workspace to send." },
                )
                draft.environments.value = listOf(env1Online)
                assertNull(vm.submissionBlock.first { it == null })

                // 6. For ACP on an offline workspace, ACP-specific message takes priority over generic workspace offline message.
                draft.environments.value = listOf(env1Offline)
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-1")),
                )
                assertEquals(
                    "The selected ACP provider is offline or unavailable. $SelectProviderToSend",
                    vm.submissionBlock.first {
                        it == "The selected ACP provider is offline or unavailable. $SelectProviderToSend"
                    },
                )

                // 7. Bringing host Online clears ACP submission block.
                draft.environments.value = listOf(env1Online)
                assertNull(vm.submissionBlock.first { it == null })
            } finally {
                vm.close()
            }
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("controls ACP probe triggering, command/args overlay guard, failure retry, and offline clearing") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val env1Online = envDescriptor("env-1", EnvironmentStatus.Online)
            val env1Offline = envDescriptor("env-1", EnvironmentStatus.Offline)
            val probedOption = sampleOption(currentValue = "fast")
            val cachedOption = sampleOption(id = "mode", name = "Mode", currentValue = "auto")
            val clientEmpty = acpClient(
                id = "acp-empty",
                name = "Empty ACP",
                environmentId = "env-1",
                command = "acp-bin",
                args = listOf("--v1"),
                online = true,
                cachedConfigOptions = emptyList(),
            )
            val clientCached = acpClient(
                id = "acp-cached",
                name = "Cached ACP",
                environmentId = "env-1",
                command = "acp-cached",
                args = emptyList(),
                online = true,
                cachedConfigOptions = listOf(cachedOption),
            )
            val clientMismatch = acpClient(
                id = "acp-mismatch",
                name = "Mismatch ACP",
                environmentId = "env-1",
                command = "acp-v2",
                args = listOf("--v2"),
                online = true,
                cachedConfigOptions = emptyList(),
            )
            val clientOfflineClear = acpClient(
                id = "acp-clear",
                name = "Clear ACP",
                environmentId = "env-1",
                command = "acp-clear",
                args = emptyList(),
                online = true,
                cachedConfigOptions = emptyList(),
            )
            val draft = InMemoryDraftPort(
                initialSettings = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-empty")),
                ),
                initialEnvironments = listOf(env1Offline),
            )
            val probe1Started = CompletableDeferred<Unit>()
            val probe1Gate = CompletableDeferred<AcpClientConfig>()
            val probe2Started = CompletableDeferred<Unit>()
            val probe2Gate = CompletableDeferred<AcpClientConfig>()
            val mismatchProbeStarted = CompletableDeferred<Unit>()
            val mismatchProbeGate = CompletableDeferred<AcpClientConfig>()
            val clearProbeStarted = CompletableDeferred<Unit>()
            val clearProbeGate = CompletableDeferred<AcpClientConfig>()

            var listCount = 0
            val probeCalls = mutableListOf<Pair<String, String>>()
            val acpPort = InMemoryAcpClientsPort(
                listHandler = {
                    listCount++
                    listOf(clientEmpty, clientCached, clientMismatch, clientOfflineClear)
                },
                probeHandler = { clientConfigId, cwd ->
                    probeCalls += clientConfigId to cwd
                    when (clientConfigId) {
                        "acp-empty" -> when (probeCalls.count { it.first == "acp-empty" }) {
                            1 -> {
                                probe1Started.complete(Unit)
                                probe1Gate.await()
                            }
                            else -> {
                                probe2Started.complete(Unit)
                                probe2Gate.await()
                            }
                        }
                        "acp-mismatch" -> {
                            mismatchProbeStarted.complete(Unit)
                            mismatchProbeGate.await()
                        }
                        "acp-clear" -> {
                            clearProbeStarted.complete(Unit)
                            clearProbeGate.await()
                        }
                        else -> error("Unexpected probe for $clientConfigId")
                    }
                },
            )
            val vm = createTestViewModel(scope, draft, acpPort)
            try {
                // While host is Offline, catalog loads with online = false and probe MUST NOT trigger.
                vm.runtimeConfiguration.state.first { state ->
                    val runner = state.runner as? RuntimeRunnerConfiguration.Acp
                    state.acpClients.size == 4 && runner != null && !runner.online
                }
                repeat(4) { yield() }
                assertEquals(emptyList(), probeCalls)

                // Bringing host Online triggers probe #1 for acp-empty and exposes probingOptions == true.
                draft.environments.value = listOf(env1Online)
                probe1Started.await()
                assertEquals(listOf("acp-empty" to "/repo"), probeCalls)
                val probingRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        (it.runner as? RuntimeRunnerConfiguration.Acp)?.probingOptions == true
                    }.runner,
                )
                assertNull(probingRunner.probeError)

                // Probe #1 fails -> probeError populated, RetryAcpProbe retries and succeeds on probe #2.
                probe1Gate.completeExceptionally(IllegalStateException("probe boom"))
                val errorRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                        runner != null && !runner.probingOptions && runner.probeError != null
                    }.runner,
                )
                assertTrue(errorRunner.probeError!!.contains("Could not load ACP options:"))

                val listCountBeforeRetry = listCount
                assertEquals(RuntimeConfigurationResult.Applied, vm.runtimeConfiguration.select(RuntimeMenuSelection.RetryAcpProbe))
                probe2Started.await()
                assertTrue(listCount > listCountBeforeRetry)
                assertEquals(listOf("acp-empty" to "/repo", "acp-empty" to "/repo"), probeCalls)

                probe2Gate.complete(
                    clientEmpty.copy(
                        cachedConfigOptions = listOf(probedOption),
                        defaults = mapOf("model" to "deep"),
                    ),
                )
                val probedState = vm.runtimeConfiguration.state.first { state ->
                    val runner = state.runner as? RuntimeRunnerConfiguration.Acp
                    runner != null && !runner.probingOptions && runner.probeError == null && runner.configOptions.isNotEmpty()
                }
                val probedRunner = assertIs<RuntimeRunnerConfiguration.Acp>(probedState.runner)
                assertEquals(listOf("model"), probedRunner.configOptions.map { it.id })
                assertEquals("deep", probedRunner.configOptions.single().currentValue)

                // RetryAcpProbe after a successful probe is a no-op (does not refresh or re-probe).
                val listCountAfterSuccess = listCount
                assertEquals(RuntimeConfigurationResult.Applied, vm.runtimeConfiguration.select(RuntimeMenuSelection.RetryAcpProbe))
                repeat(4) { yield() }
                assertEquals(listCountAfterSuccess, listCount)
                assertEquals(2, probeCalls.size)

                // Switching to a client with non-empty cachedConfigOptions does NOT trigger probing.
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-cached")),
                )
                val cachedRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        (it.runner as? RuntimeRunnerConfiguration.Acp)?.clientConfigId == "acp-cached"
                    }.runner,
                )
                assertEquals(listOf("mode"), cachedRunner.configOptions.map { it.id })
                repeat(4) { yield() }
                assertEquals(2, probeCalls.size)

                // Probe result with mismatched command/args must NOT overwrite menuClients options.
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-mismatch")),
                )
                mismatchProbeStarted.await()
                vm.runtimeConfiguration.state.first {
                    val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                    runner != null && runner.clientConfigId == "acp-mismatch" && runner.probingOptions
                }
                mismatchProbeGate.complete(
                    clientMismatch.copy(
                        command = "acp-v1-stale",
                        cachedConfigOptions = listOf(probedOption),
                        defaults = mapOf("model" to "deep"),
                    ),
                )
                val mismatchRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                        runner != null && runner.clientConfigId == "acp-mismatch" && !runner.probingOptions
                    }.runner,
                )
                assertEquals(emptyList(), mismatchRunner.configOptions)
                assertEquals(3, probeCalls.size)

                // Host going Offline after a failed probe clears probeError.
                draft.settings.value = NewSessionDraftSettings(
                    cwd = AgentCwd("env-1", "/repo"),
                    providerSelection = DraftProviderSelection.Selected(AgentProviderConfig.Acp("acp-clear")),
                )
                clearProbeStarted.await()
                vm.runtimeConfiguration.state.first {
                    val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                    runner != null && runner.clientConfigId == "acp-clear" && runner.probingOptions
                }
                clearProbeGate.completeExceptionally(IllegalStateException("clearable failure"))
                vm.runtimeConfiguration.state.first {
                    val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                    runner != null && runner.clientConfigId == "acp-clear" && runner.probeError != null
                }
                draft.environments.value = listOf(env1Offline)
                val clearedRunner = assertIs<RuntimeRunnerConfiguration.Acp>(
                    vm.runtimeConfiguration.state.first {
                        val runner = it.runner as? RuntimeRunnerConfiguration.Acp
                        runner != null && !runner.online && runner.probeError == null && !runner.probingOptions
                    }.runner,
                )
                assertNull(clearedRunner.probeError)
                assertFalse(clearedRunner.probingOptions)
            } finally {
                vm.close()
            }
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private fun createTestViewModel(
    scope: CoroutineScope,
    draft: InMemoryDraftPort,
    acpPort: NewSessionAcpClientsPort,
) = DefaultNewSessionViewModelFactory(
    createDraft = { _, _ -> draft },
    models = MutableStateFlow<List<ModelInfo>>(emptyList()),
    sessions = FakeAgentTabRegistry(),
    scope = scope,
    acpClients = acpPort,
).create(NewSessionViewModelArguments())

private data class SubmitCheck(
    val expectedRevision: Long,
    val cwd: AgentCwd,
    val provider: AgentProviderConfig.Acp,
    val allowed: Boolean,
)

private class InMemoryDraftPort(
    initialSettings: NewSessionDraftSettings,
    initialEnvironments: List<EnvironmentDescriptor>,
    initialCatalog: List<ProviderCatalogEntry> = emptyList(),
) : NewSessionDraftPort {
    override val settings = MutableStateFlow(initialSettings)
    override val composer: ComposerViewModel = StubComposerViewModel()
    override val providerCatalog = MutableStateFlow(initialCatalog)
    override val environmentId = MutableStateFlow(initialSettings.cwd?.environmentId.orEmpty())
    override val environments = MutableStateFlow(initialEnvironments)

    val selectedProviders = mutableListOf<Pair<AgentCwd?, AgentProviderConfig>>()
    val submitChecks = mutableListOf<SubmitCheck>()

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) = Unit

    override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) {
        selectedProviders += expectedCwd to configuration
        val selection = when (configuration) {
            is AgentProviderConfig.Responses -> configuration.toSelection()
            is AgentProviderConfig.Gemini -> configuration
            is AgentProviderConfig.Acp -> configuration
        }
        val nextCwd = expectedCwd ?: settings.value.cwd
        if (nextCwd != null) environmentId.value = nextCwd.environmentId
        settings.value = settings.value.copy(
            cwd = nextCwd,
            providerSelection = DraftProviderSelection.Selected(selection),
        )
    }

    override fun updateWorkingDirectory(path: String) {
        val current = settings.value.cwd ?: return
        settings.value = settings.value.copy(cwd = current.copy(path = path))
    }

    override suspend fun <T> submit(
        expectedRevision: Long,
        canUseAcp: (AgentCwd, AgentProviderConfig.Acp) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T? {
        val current = settings.value
        val cwd = current.cwd ?: return null
        val provider = current.providerConfig ?: return null
        if (provider is AgentProviderConfig.Acp) {
            val allowed = canUseAcp(cwd, provider)
            submitChecks += SubmitCheck(expectedRevision, cwd, provider, allowed)
            if (!allowed) return null
        }
        return open(AgentId(expectedRevision.toInt()))
    }

    override fun close() = Unit
}

private class InMemoryAcpClientsPort(
    private val listHandler: suspend () -> List<AcpClientConfig>,
    private val probeHandler: suspend (clientConfigId: String, cwd: String) -> AcpClientConfig = { _, _ ->
        error("Probe not expected in this test")
    },
) : NewSessionAcpClientsPort {
    val reportedFailures = mutableListOf<Throwable>()
    val firstFailure = CompletableDeferred<Throwable>()

    override suspend fun listClientConfigs(): List<AcpClientConfig> = listHandler()

    override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String): AcpClientConfig =
        probeHandler(clientConfigId, cwd)

    override fun reportFailure(failure: Throwable) {
        reportedFailures += failure
        firstFailure.complete(failure)
    }
}

private class StubComposerViewModel : ComposerViewModel {
    private val mutableState = MutableStateFlow(ComposerState(ComposerOwnerId("new-session-test")))
    override val state: StateFlow<ComposerState> = mutableState.asStateFlow()
    override fun update(text: String, cursorOffset: Int): Long {
        val next = mutableState.value.revision + 1
        mutableState.value = mutableState.value.copy(text = text, cursorOffset = cursorOffset, revision = next)
        return next
    }
    override fun clear(expectedRevision: Long): Boolean = false
    override suspend fun submit(expectedRevision: Long) = Unit
    override fun close() = Unit
}

private class FakeAgentTabRegistry : AgentTabRegistry {
    override val initialNotFound: Flow<AgentTabViewModel> = emptyFlow()
    override suspend fun acquire(
        agentId: AgentId,
        activate: Boolean,
        retainOnInitialFailure: Boolean,
    ): AgentTabViewModel = StubNewSessionTab(agentId)
    override suspend fun awaitReady(target: AgentTabViewModel, rootOnly: Boolean) = Unit
    override suspend fun release(target: AgentTabViewModel) = Unit
    override suspend fun renameAgent(agentId: AgentId, name: String) = Unit
    override suspend fun archiveSession(rootAgentId: AgentId) = Unit
    override suspend fun unarchiveSession(rootAgentId: AgentId) = Unit
    override suspend fun resumeAgent(agentId: AgentId) = Unit
    override suspend fun delete(rootAgentId: AgentId): Boolean = false
    override suspend fun shutdown() = Unit
}

private class StubNewSessionTab(override val agentId: AgentId) : AgentTabViewModel {
    override val agent: StateFlow<AgentViewModel?> = MutableStateFlow<AgentViewModel?>(null).asStateFlow()
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        MutableStateFlow(PersistedSessionLifecycleState.Open).asStateFlow()
    override val activated: Boolean = true
    override fun activate() = Unit
    override fun close() = Unit
    override suspend fun shutdown() = Unit
}

private fun envDescriptor(id: String, status: EnvironmentStatus): EnvironmentDescriptor =
    EnvironmentDescriptor(
        environmentId = EnvironmentId(id),
        displayName = "Host-$id",
        osPlatform = OsPlatform.Linux,
        hostname = "$id.local",
        status = status,
    )

private fun acpClient(
    id: String,
    name: String,
    environmentId: String,
    online: Boolean,
    command: String = "acp-bin",
    args: List<String> = emptyList(),
    defaults: Map<String, String> = emptyMap(),
    cachedConfigOptions: List<AcpConfigOption> = emptyList(),
): AcpClientConfig = AcpClientConfig(
    id = id,
    name = name,
    environmentId = environmentId,
    environmentName = "Host-$environmentId",
    command = command,
    args = args,
    defaults = defaults,
    cachedConfigOptions = cachedConfigOptions,
    online = online,
    updatedAt = Instant.parse("2026-12-21T00:00:00Z"),
)

private fun sampleOption(
    id: String = "model",
    name: String = "Model",
    currentValue: String = "fast",
): AcpConfigOption = AcpConfigOption(
    id = id,
    name = name,
    category = id,
    currentValue = currentValue,
    options = listOf(
        AcpConfigChoice(value = "fast", name = "Fast"),
        AcpConfigChoice(value = "deep", name = "Deep"),
    ),
)

private fun providerCatalogEntry(id: String, protocol: ProviderProtocol): ProviderCatalogEntry {
    val models = protocol.builtInModels()
    val compaction = if (protocol == ProviderProtocol.GeminiInteractions) {
        ProviderCompactionStrategy.Disabled
    } else {
        ProviderCompactionStrategy.LocalSummary()
    }
    return ProviderCatalogEntry(
        provider = ProviderSummary(
            id = id,
            label = id,
            protocol = protocol,
            capabilities = setOf(ProviderCapability.Llm),
            compactionStrategy = compaction,
            updatedAt = Instant.parse("2026-12-21T00:00:00Z"),
        ),
        baseModels = models,
        catalogStatus = ModelCatalogStatus(ModelCatalogSource.BuiltIn, models.size),
    )
}
