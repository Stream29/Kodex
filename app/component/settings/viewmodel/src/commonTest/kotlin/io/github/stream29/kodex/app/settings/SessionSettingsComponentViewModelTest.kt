@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

val sessionSettingsComponentViewModelTest by testSuite {
    test("Responses target projects bound provider catalog order then missing current without revision changes") {
        runTest {
            val source = SettingsSource()
            val catalogs = MutableStateFlow(
                listOf(
                    sessionCatalog("prov-1", listOf(model("z"), model("a"), model("z"))),
                    sessionCatalog("prov-2", listOf(model("other-1"))),
                ),
            )
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, catalogs), this)
            try {
                val initial = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals("Original", initial.snapshot.sessionName)
                assertEquals(listOf("prov-1", "prov-2"), initial.providerOptions.map { it.id })
                assertEquals(listOf("z", "a", "current"), initial.modelOptions.map { it.value })
                catalogs.value = listOf(sessionCatalog("prov-1", listOf(model("current"), model("b"))))
                runCurrent()
                val next = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(7L, next.snapshot.revision)
                assertEquals(listOf("current", "b"), next.modelOptions.map { it.value })
                assertTrue(source.reconfigures.isEmpty())
                assertTrue(source.settingsWrites.isEmpty())
            } finally {
                vm.close()
            }
            assertEquals(1, source.closes)
        }
    }

    test("Responses execution updates trigger tryReconfigureExecution and non-execution updates trigger tryUpdateSettings") {
        runTest {
            val source = SettingsSource()
            val catalogs = MutableStateFlow(
                listOf(
                    sessionCatalog("prov-1", listOf(model("current"), model("next"))),
                    sessionCatalog("prov-2", listOf(model("p2-first"), model("p2-second"))),
                ),
            )
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, catalogs), this)
            try {
                vm.updateProvider(7, "prov-2")
                vm.updateModel(7, OpenAiModelId("next"))
                vm.updateReasoningEffort(7, ReasoningEffort.Max)
                vm.updateServiceTier(7, ServiceTier.Flex)
                vm.updateRequestUserInputMode(7, RequestUserInputMode.NoQuestion)
                vm.updateAutoCompactionTokenLimit(7, 150_000L)
                assertTrue(source.reconfigures.isEmpty())
                assertTrue(source.settingsWrites.isEmpty())
                runCurrent()

                assertEquals(4, source.reconfigures.size)
                val provSwitch = assertIs<ExecutionRunnerTarget.Responses>(
                    assertIs<ExecutionConfigurationIntent.Target>(source.reconfigures[0].second).runner,
                )
                assertEquals("prov-2", provSwitch.providerId)
                assertEquals(OpenAiModelId("p2-first"), provSwitch.model)

                assertEquals(
                    ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("next")),
                    source.reconfigures[1].second,
                )
                assertEquals(
                    ReasoningEffort.Max,
                    assertIs<ExecutionConfigurationIntent.Patch.ReasoningOptions>(source.reconfigures[2].second).value.effort,
                )
                assertEquals(
                    ExecutionConfigurationIntent.Patch.Tier(ServiceTier.Flex),
                    source.reconfigures[3].second,
                )

                assertEquals(2, source.settingsWrites.size)
                assertEquals(RequestUserInputMode.NoQuestion, source.settingsWrites[0].second.requestUserInputMode)
                assertEquals(150_000L, source.settingsWrites[1].second.autoCompactionTokenLimit)
            } finally {
                vm.close()
            }
        }
    }

    test("polymorphic ACP session projects client options, updates overrides, and switches between Acp and Responses") {
        runTest {
            val acpClientA = AcpClientConfig(
                id = "acp-agy",
                name = "agy",
                environmentId = "env-thinkpad",
                environmentName = "thinkpad-ubuntu",
                command = "agy",
                args = listOf("--acp"),
                defaults = mapOf("model" to "gemini-4-carbon"),
                cachedConfigOptions = listOf(
                    AcpConfigOption(
                        id = "model",
                        name = "Model",
                        currentValue = "gemini-4-carbon",
                        options = listOf(
                            AcpConfigChoice("gemini-4-carbon", "Gemini 4 Carbon"),
                            AcpConfigChoice("gemini-4-neon", "Gemini 4 Neon"),
                        ),
                    ),
                ),
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0L),
            )
            val acpClientB = acpClientA.copy(
                id = "acp-claude",
                name = "claude-code",
                defaults = mapOf("mode" to "code"),
            )
            val source = SettingsSource(
                initialSettings = KodexAgentSettings(
                    cwd = AgentCwd("env-thinkpad", "/repo"),
                    name = "ACP Session",
                    runner = AgentRunnerSettings.Acp(
                        AgentProviderConfig.Acp(
                            clientConfigId = "acp-agy",
                            configOverrides = mapOf("model" to "gemini-4-carbon"),
                        ),
                    ),
                ),
            )
            val catalogs = MutableStateFlow(listOf(sessionCatalog("prov-1", listOf(model("gpt-5.6-sol")))))
            val clients = MutableStateFlow(listOf(acpClientA, acpClientB))
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, catalogs, acpClients = clients),
                this,
            )
            try {
                val available = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(1, available.acpConfigOptions.size)
                assertEquals("model", available.acpConfigOptions.single().id)

                // Update dynamic ACP config option
                vm.updateAcpConfigOption(7, "model", "gemini-4-neon")
                // Switch ACP client profile
                vm.selectAcpClient(7, "acp-claude")
                vm.updateProvider(7, "prov-1")
                runCurrent()

                assertEquals(3, source.reconfigures.size)
                assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("model", "gemini-4-neon"), source.reconfigures[0].second)

                val switchClientReq = assertIs<ExecutionConfigurationIntent.Target>(source.reconfigures[1].second)
                assertEquals(AgentCwd("env-thinkpad", "/repo"), switchClientReq.cwd)
                assertEquals("acp-claude", assertIs<ExecutionRunnerTarget.Acp>(switchClientReq.runner).clientConfigId)

                val toResponsesReq = assertIs<ExecutionConfigurationIntent.Target>(source.reconfigures[2].second)
                assertEquals("env-thinkpad", toResponsesReq.cwd.environmentId)
                val responsesRunner = assertIs<ExecutionRunnerTarget.Responses>(toResponsesReq.runner)
                assertEquals("prov-1", responsesRunner.providerId)
                assertEquals(OpenAiModelId("gpt-5.6-sol"), responsesRunner.model)
            } finally {
                vm.close()
            }
        }
    }

    test("cross-environment ACP workspace is staged and selects only the target host's online provider atomically") {
        runTest {
            val source = acpSource()
            val hosts = MutableStateFlow(listOf(settingsEnvironment("env-1"), settingsEnvironment("env-2")))
            val clients = MutableStateFlow(listOf(
                settingsAcpClient("bound", "env-1"),
                settingsAcpClient("other", "env-2"),
                settingsAcpClient("offline", "env-2", online = false),
                settingsAcpClient("third", "env-3"),
            ))
            val responses = sessionCatalog("responses", listOf(model("target-model")))
            val image = responses.copy(provider = responses.provider.copy(id = "image", capabilities = setOf(ProviderCapability.Image)))
            val catalogs = MutableStateFlow(listOf(responses, image))
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, catalogs, clients, hosts, createDirectoryPicker = { _, path -> SettingsBrowser(path) }),
                this,
            )
            try {
                val initial = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(listOf("responses"), initial.providerOptions.map { it.id })
                assertEquals(listOf("bound"), initial.acpClientOptions.map { it.id })
                vm.chooseWorkspace(7, "env-2", "/target")
                runCurrent()
                assertTrue(source.reconfigures.isEmpty())
                val staged = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(AgentCwd("env-2", "/target"), staged.pendingCwd)
                assertEquals(source.settings, staged.snapshot.settings)
                assertTrue(staged.acpConfigOptions.isEmpty())
                assertEquals(listOf("other" to true, "offline" to false), staged.acpClientOptions.map { it.id to it.online })
                vm.updateAcpConfigOption(7, "mode", "old-provider")
                vm.updateProvider(7, "image")
                vm.selectAcpClient(7, "bound")
                vm.selectAcpClient(7, "offline")
                hosts.value = hosts.value.map { if (it.environmentId.value == "env-2") it.copy(status = EnvironmentStatus.Offline) else it }
                vm.selectAcpClient(7, "other")
                runCurrent()
                assertTrue(source.reconfigures.isEmpty())
                assertTrue(assertIs<SessionSettingsState.Available>(vm.state.value).acpClientOptions.none { it.online })
                hosts.value = hosts.value.map { it.copy(status = EnvironmentStatus.Online) }
                vm.selectAcpClient(7, "other")
                vm.updateProvider(7, "responses") // A second choice for the same in-flight draft is ignored.
                runCurrent()
                val (revision, request) = source.reconfigures.single()
                assertEquals(7L, revision)
                val target = assertIs<ExecutionConfigurationIntent.Target>(request)
                assertEquals(staged.pendingCwd, target.cwd)
                assertEquals(ExecutionRunnerTarget.Acp("other", mapOf("mode" to "default")), target.runner)
                val queued = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(staged.pendingCwd, queued.pendingCwd)
                assertTrue(queued.snapshot.executionConfigurationQueued)
                assertFalse(queued.reconfigureConfirmed)
                source.dequeue()
                runCurrent()
                source.applyTarget(target)
                runCurrent()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
                assertTrue(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureConfirmed)
            } finally {
                vm.close()
            }
        }
    }

    test("staged workspace survives browse and rejection but is discarded on return, hide, or external refresh") {
        runTest {
            val source = acpSource()
            val hosts = MutableStateFlow(listOf(settingsEnvironment("env-1"), settingsEnvironment("env-2")))
            val catalogs = MutableStateFlow(listOf(sessionCatalog("responses", listOf(model("target-model")))))
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, catalogs, environments = hosts, createDirectoryPicker = { _, path -> SettingsBrowser(path) }),
                this,
            )
            try {
                vm.chooseWorkspace(7, "env-2", "/staged")
                vm.requestWorkingDirectory(7)
                val reopened = assertNotNull(vm.directoryPicker.value)
                assertEquals("env-2", assertIs<WorkspaceDirectoryViewModel>(reopened.selection).draft.value.environmentId)
                vm.dismissWorkingDirectoryPicker(reopened)
                assertEquals(AgentCwd("env-2", "/staged"), assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
                vm.chooseWorkspace(7, "env-1", "/initial")
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
                vm.chooseWorkspace(7, "env-2", "/staged")
                vm.hidePage()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
                vm.chooseWorkspace(7, "env-2", "/staged")
                source.publish(revision = 8, cwd = "/external")
                vm.updateProvider(7, "responses")
                runCurrent()
                assertTrue(source.reconfigures.isEmpty())
                assertEquals(AgentCwd("env-1", "/external"), assertIs<SessionSettingsState.Available>(vm.state.value).effectiveCwd)
                vm.chooseWorkspace(8, "env-2", "/staged")
                vm.updateProvider(8, "responses")
                runCurrent()
                source.dequeue()
                runCurrent()
                source.reject()
                runCurrent()
                val rejected = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals(AgentCwd("env-2", "/staged"), rejected.pendingCwd)
                assertNotNull(rejected.reconfigureError)
                vm.updateProvider(8, "responses")
                runCurrent()
                val request = assertIs<ExecutionConfigurationIntent.Target>(source.reconfigures.last().second)
                assertEquals(rejected.pendingCwd, request.cwd)
                assertEquals(OpenAiModelId("target-model"), assertIs<ExecutionRunnerTarget.Responses>(request.runner).model)
                source.dequeue()
                source.applyTarget(request)
                runCurrent()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
            } finally {
                vm.close()
            }
        }
    }

    test("Responses workspace moves immediately with the existing provider intact") {
        runTest {
            val source = SettingsSource()
            val hosts = MutableStateFlow(listOf(settingsEnvironment("env-1"), settingsEnvironment("env-2")))
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, MutableStateFlow(emptyList()), environments = hosts,
                    createDirectoryPicker = { _, path -> SettingsBrowser(path) }),
                this,
            )
            try {
                vm.chooseWorkspace(7, "env-2", "/remote")
                runCurrent()
                val request = assertIs<ExecutionConfigurationIntent.Target>(source.reconfigures.single().second)
                assertEquals(AgentCwd("env-2", "/remote"), request.cwd)
                assertEquals("prov-1", assertIs<ExecutionRunnerTarget.Responses>(request.runner).providerId)
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).pendingCwd)
            } finally {
                vm.close()
            }
        }
    }

    test("reconfigure rejection surfaces user-facing error and can be dismissed") {
        runTest {
            val source = SettingsSource()
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, MutableStateFlow(emptyList())),
                this,
            )
            try {
                vm.updateModel(7, OpenAiModelId("next"))
                runCurrent()
                source.reject(commandId = "unrelated")
                runCurrent()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)
                source.reject()
                runCurrent()
                val available = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals("The current turn is still running. Try again after it finishes.", available.reconfigureError)
                vm.dismissReconfigureError()
                runCurrent()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)
            } finally {
                vm.close()
            }
        }
    }

    test("dequeue without matching progress is unknown, and loss of the target resets tracking") {
        runTest {
            val source = SettingsSource()
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, MutableStateFlow(emptyList())),
                this,
            )
            try {
                vm.updateModel(7, OpenAiModelId("next"))
                runCurrent()
                assertTrue(assertIs<SessionSettingsState.Available>(vm.state.value).snapshot.executionConfigurationQueued)
                source.dequeue()
                runCurrent()

                // A disconnect suspends the dequeue evidence window until there is a fresh queue.
                source.controlsSnapshot.value = null
                runCurrent()
                advanceTimeBy(3_000)
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)
                source.controlsSnapshot.value = ControlsSnapshot(0, emptyList())
                runCurrent()
                advanceTimeBy(2_001)
                val unknown = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals("Configuration outcome unknown. Check the current configuration.", unknown.reconfigureError)
                assertFalse(unknown.reconfigureConfirmed)
                assertNull(unknown.pendingConfigurationLabel)

                vm.updateModel(7, OpenAiModelId("another"))
                runCurrent()
                source.controlsSnapshot.value = null
                source.state.value = SessionSettingsDataState.Unavailable
                runCurrent()
                assertEquals(SessionSettingsState.Unavailable, vm.state.value)
                source.reject() // Not replayed onto a newly available target.
                source.publish()
                source.controlsSnapshot.value = ControlsSnapshot(0, emptyList())
                advanceTimeBy(3_000)
                val reset = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertNull(reset.pendingConfigurationLabel)
                assertNull(reset.reconfigureError)
                assertFalse(reset.reconfigureConfirmed)
            } finally {
                vm.close()
            }
        }
    }

    test("the active ACP options stream confirms a matching patch before persisted settings arrive") {
        runTest {
            val source = acpSource()
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, MutableStateFlow(emptyList())),
                this,
            )
            try {
                vm.updateAcpConfigOption(7, "mode", "new-mode")
                runCurrent()
                source.dequeue()
                runCurrent()
                val previous = assertIs<SessionSettingsDataState.Available>(source.state.value).snapshot
                source.state.value = SessionSettingsDataState.Available(previous.copy(
                    liveAcpConfigOptions = listOf(AcpConfigOption("mode", "Mode", currentValue = "new-mode")),
                ))
                runCurrent()
                val confirmed = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertTrue(confirmed.reconfigureConfirmed)
                assertNull(confirmed.reconfigureError)
                assertNull(confirmed.pendingConfigurationLabel)
            } finally {
                vm.close()
            }
        }
    }

    test("reconfigure sends unexpected failure to the existing reporter once and cancellation closes the local wait") {
        runTest {
            val source = SettingsSource()
            val reports = mutableListOf<Pair<Throwable, String>>()
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source, MutableStateFlow(emptyList()),
                    reportUnhandledError = { failure, cwd -> reports += failure to cwd },
                ),
                this,
            )
            try {
                val unexpected = IllegalStateException("Reconfiguration failed")
                source.onWrite = { throw unexpected }
                vm.updateModel(7, OpenAiModelId("next"))
                runCurrent()
                assertEquals(listOf<Pair<Throwable, String>>(unexpected to "/initial"), reports)
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)

                source.onWrite = {}
                vm.updateModel(7, OpenAiModelId("next"))
                runCurrent()
                assertEquals(2, source.reconfigures.size)
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)

                val entered = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                source.onWrite = {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                vm.updateModel(7, OpenAiModelId("later"))
                runCurrent()
                assertTrue(entered.isCompleted)
                vm.close()
                runCurrent()
                assertTrue(cancelled.isCompleted)
                assertEquals(listOf<Pair<Throwable, String>>(unexpected to "/initial"), reports)
            } finally {
                vm.close()
            }
        }
    }

    test("stale unavailable and noneditable config admission never creates browsers or writes") {
        runTest {
            val source = SettingsSource()
            var creations = 0
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> creations++; SettingsBrowser(path) },
                ),
                this,
            )
            try {
                vm.updateModel(6, OpenAiModelId("wrong"))
                vm.requestWorkingDirectory(6)
                source.publish(editable = false)
                vm.updateServiceTier(7, ServiceTier.Fast)
                vm.requestWorkingDirectory(7)
                source.state.value = SessionSettingsDataState.Unavailable
                vm.updateReasoningEffort(7, ReasoningEffort.High)
                vm.requestWorkingDirectory(7)
                vm.requestRename(7)
                runCurrent()
                assertEquals(0, creations)
                assertTrue(source.reconfigures.isEmpty())
                assertTrue(source.settingsWrites.isEmpty())
                assertNull(vm.rename.value)
                assertEquals(SessionSettingsState.Unavailable, vm.state.value)
            } finally {
                vm.close()
            }
        }
    }

    test("rename is owned by exact child and trims with revision-only not editable admission") {
        runTest {
            val source = SettingsSource()
            source.publish(editable = false)
            val vm = createSessionSettingsViewModel(SessionSettingsDependencies(source, MutableStateFlow(emptyList())), this)
            try {
                vm.requestRename(7)
                val first = assertNotNull(vm.rename.value)
                assertEquals("Original", first.viewModel.draftName.value)
                first.viewModel.updateDraftName("  Trimmed  ")
                first.viewModel.rename()
                assertTrue(source.renames.isEmpty())
                runCurrent()
                assertEquals(listOf(7L to "Trimmed"), source.renames)
                vm.requestRename(7)
                val replacement = assertNotNull(vm.rename.value)
                assertFalse(first.viewModel.isActive)
                assertFalse(vm.dismissRename(first))
                assertSame(replacement, vm.rename.value)
                assertTrue(vm.dismissRename(replacement))
            } finally {
                vm.close()
            }
        }
    }

    test("directory replacement owns browser and selects via reconfigureExecution") {
        runTest {
            val source = SettingsSource()
            val browsers = mutableListOf<SettingsBrowser>()
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    createDirectoryPicker = { _, path -> SettingsBrowser(path).also(browsers::add) },
                ),
                this,
            )
            try {
                vm.requestWorkingDirectory(7)
                val first = assertNotNull(vm.directoryPicker.value)
                vm.requestWorkingDirectory(7)
                val next = assertNotNull(vm.directoryPicker.value)
                assertSame(browsers[1], next.selection.picker)
                assertEquals(1, browsers[0].closes)
                assertFailsWith<IllegalStateException> { first.selection.select("/late") }
                assertFalse(vm.dismissWorkingDirectoryPicker(first))
                assertSame(next, vm.directoryPicker.value)
                next.selection.select("/chosen")
                assertNull(vm.directoryPicker.value)
                assertEquals(1, browsers[1].closes)
                runCurrent()
                assertEquals(ExecutionConfigurationIntent.Patch.WorkingDirectory("/chosen"), source.reconfigures.single().second)
            } finally {
                vm.close()
            }
        }
    }

    test("public close cancels pending work and closes source without failure report") {
        runTest {
            val source = SettingsSource()
            var cancelled = false
            var reports = 0
            source.onWrite = { try { awaitCancellation() } finally { cancelled = true } }
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source,
                    MutableStateFlow(emptyList()),
                    reportUnhandledError = { _, _ -> reports++ },
                ),
                this,
            )
            vm.updateServiceTier(7, ServiceTier.Fast)
            vm.requestRename(7)
            val queuedRename = assertNotNull(vm.rename.value)
            queuedRename.viewModel.updateDraftName("queued")
            queuedRename.viewModel.rename()
            runCurrent()
            vm.close()
            vm.close()
            runCurrent()
            assertTrue(cancelled)
            assertTrue(source.renames.isEmpty())
            assertEquals(0, reports)
            assertEquals(1, source.closes)
            assertEquals(SessionSettingsState.Unavailable, vm.state.value)
        }
    }
}

private fun model(id: String) = ModelInfo(OpenAiModelId(id), id)

private suspend fun SessionSettingsViewModel.chooseWorkspace(revision: Long, environmentId: String, path: String) {
    requestWorkingDirectory(revision)
    val selection = assertIs<WorkspaceDirectoryViewModel>(directoryPicker.value?.selection)
    selection.chooseEnvironment(environmentId)
    selection.select(path)
}

private fun acpSource() = SettingsSource(KodexAgentSettings(
    cwd = AgentCwd("env-1", "/initial"),
    name = "ACP session",
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("bound")),
))

internal fun settingsEnvironment(id: String, status: EnvironmentStatus = EnvironmentStatus.Online) =
    EnvironmentDescriptor(EnvironmentId(id), id, OsPlatform.Linux, id, EnvironmentCapabilities(), status)

internal fun settingsAcpClient(id: String, host: String, online: Boolean = true) =
    AcpClientConfig(id, id, host, command = id, defaults = mapOf("mode" to "default"),
        online = online, updatedAt = Instant.fromEpochMilliseconds(0))

private fun sessionCatalog(id: String, models: List<ModelInfo>) = ProviderCatalogEntry(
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

private class SettingsSource(
    initialSettings: KodexAgentSettings = KodexAgentSettings(
        cwd = AgentCwd("env-1", "/initial"),
        name = "Original",
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(
                providerId = "prov-1",
                model = OpenAiModelId("current"),
                reasoningEffort = ReasoningEffort.Medium,
                serviceTier = ServiceTier.Default,
            ),
        ),
        requestUserInputMode = RequestUserInputMode.AskUser,
    ),
) : SessionSettingsDataSource {
    val settings = initialSettings
    private val initial = SessionSettingsSnapshot(7, initialSettings.name.ifBlank { "Original" }, settings, true)
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Available(initial))
    val settingsWrites = mutableListOf<Pair<Long, KodexAgentSettings>>()
    override val controlsSnapshot = MutableStateFlow<ControlsSnapshot?>(ControlsSnapshot(0, emptyList()))
    override val turnErrors = MutableSharedFlow<TurnError>(extraBufferCapacity = 8)
    val reconfigures = mutableListOf<Pair<Long, ExecutionConfigurationIntent>>()
    private var lastId: String? = null
    val renames = mutableListOf<Pair<Long, String>>()
    var closes = 0
    var updateResult = true
    var onWrite: suspend () -> Unit = {}

    fun dequeue() {
        val controls = checkNotNull(controlsSnapshot.value)
        controlsSnapshot.value = ControlsSnapshot(controls.version + 1, emptyList())
    }

    fun reject(commandId: String = checkNotNull(lastId)) {
        check(turnErrors.tryEmit(TurnError(
            commandId, "reconfigure_execution", "AGENT_BUSY", "The current turn is still running. Try again after it finishes.",
        )))
    }

    fun applyTarget(target: ExecutionConfigurationIntent.Target) {
        val provider = when (val runner = target.runner) {
            is ExecutionRunnerTarget.Responses ->
                AgentProviderConfig.Responses(checkNotNull(runner.providerId), runner.model, runner.reasoning.effort, runner.serviceTier)
            is ExecutionRunnerTarget.Acp -> AgentProviderConfig.Acp(runner.clientConfigId, runner.configOverrides)
        }
        val current = assertIs<SessionSettingsDataState.Available>(state.value).snapshot
        state.value = SessionSettingsDataState.Available(current.copy(
            revision = current.revision + 1,
            settings = current.settings.copy(cwd = target.cwd, runner = AgentRunnerSettings.fresh(provider)),
        ))
    }

    fun publish(revision: Long = 7, editable: Boolean = true, cwd: String = settings.cwd.path) {
        state.value = SessionSettingsDataState.Available(
            initial.copy(revision = revision, editable = editable, settings = settings.copy(cwd = settings.cwd.copy(path = cwd))),
        )
    }

    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean {
        settingsWrites += expectedRevision to settings
        onWrite()
        return updateResult
    }

    override suspend fun submitExecutionConfiguration(
        expectedRevision: Long,
        commandId: String,
        intent: ExecutionConfigurationIntent,
    ): TurnControlAccepted {
        reconfigures += expectedRevision to intent
        lastId = commandId
        onWrite()
        val controls = checkNotNull(controlsSnapshot.value)
        controlsSnapshot.value = ControlsSnapshot(controls.version + 1, controls.commands + TurnControl.ReconfigureExecution(commandId, null, intent))
        return TurnControlAccepted(commandId)
    }

    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean {
        renames += expectedRevision to sessionName
        return true
    }

    override fun close() {
        closes++
    }
}

private class SettingsBrowser(path: String) : DirectoryPickerViewModel {
    override val state = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Ready(1, path, path, emptyList(), null, emptyMap()),
        ),
    )
    override val effects = emptyFlow<DirectoryPickerEffect>()
    var closes = 0
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun updateFilter(query: String) = Unit
    override fun clearFilter() = Unit
    override fun retry() = Unit
    override fun confirm() = Unit
    override fun close() {
        closes++
    }
}
