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
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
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
                val provSwitch = assertIs<AgentProviderConfig.Responses>(source.reconfigures[0].second.targetProviderConfig)
                assertEquals("prov-2", provSwitch.providerId)
                assertEquals(OpenAiModelId("p2-first"), provSwitch.model)

                assertEquals(
                    OpenAiModelId("next"),
                    assertIs<AgentProviderConfig.Responses>(source.reconfigures[1].second.targetProviderConfig).model,
                )
                assertEquals(
                    ReasoningEffort.Max,
                    assertIs<AgentProviderConfig.Responses>(source.reconfigures[2].second.targetProviderConfig).reasoningEffort,
                )
                assertEquals(
                    ServiceTier.Flex,
                    assertIs<AgentProviderConfig.Responses>(source.reconfigures[3].second.targetProviderConfig).serviceTier,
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
                environmentId = "env-mac",
                environmentName = "macbook-pro",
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
                // Switch from Acp to Built-in Responses
                vm.switchRunnerToResponses(7, "env-thinkpad")
                runCurrent()

                assertEquals(3, source.reconfigures.size)
                val optReq = source.reconfigures[0].second
                val optRunner = assertIs<AgentProviderConfig.Acp>(optReq.targetProviderConfig)
                assertEquals("gemini-4-neon", optRunner.configOverrides["model"])

                val switchClientReq = source.reconfigures[1].second
                assertEquals("env-mac", switchClientReq.targetCwd.environmentId)
                assertEquals("acp-claude", assertIs<AgentProviderConfig.Acp>(switchClientReq.targetProviderConfig).clientConfigId)

                val toResponsesReq = source.reconfigures[2].second
                assertEquals("env-thinkpad", toResponsesReq.targetCwd.environmentId)
                val responsesRunner = assertIs<AgentProviderConfig.Responses>(toResponsesReq.targetProviderConfig)
                assertEquals("prov-1", responsesRunner.providerId)
                assertEquals(OpenAiModelId("gpt-5.6-sol"), responsesRunner.model)
            } finally {
                vm.close()
            }
        }
    }

    test("reconfigure rejection surfaces user-facing error and can be dismissed") {
        runTest {
            val source = SettingsSource()
            source.reconfigureResult = ReconfigureAgentExecutionResult.Rejected(
                reason = ReconfigureAgentExecutionRejection.AgentBusy,
                message = "Turn is currently running.",
            )
            val vm = createSessionSettingsViewModel(
                SessionSettingsDependencies(source, MutableStateFlow(emptyList())),
                this,
            )
            try {
                vm.updateModel(7, OpenAiModelId("next"))
                runCurrent()
                val available = assertIs<SessionSettingsState.Available>(vm.state.value)
                assertEquals("Turn is currently running.", available.reconfigureError)
                vm.dismissReconfigureError()
                runCurrent()
                assertNull(assertIs<SessionSettingsState.Available>(vm.state.value).reconfigureError)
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
                assertEquals("/chosen", source.reconfigures.single().second.targetCwd.path)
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
            turnState = "ts-1",
        ),
        requestUserInputMode = RequestUserInputMode.AskUser,
    ),
) : SessionSettingsDataSource {
    val settings = initialSettings
    private val initial = SessionSettingsSnapshot(7, initialSettings.name.ifBlank { "Original" }, settings, true)
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Available(initial))
    val settingsWrites = mutableListOf<Pair<Long, KodexAgentSettings>>()
    val reconfigures = mutableListOf<Pair<Long, ReconfigureAgentExecutionRequest>>()
    val renames = mutableListOf<Pair<Long, String>>()
    var closes = 0
    var updateResult = true
    var reconfigureResult: ReconfigureAgentExecutionResult? = null
    var onWrite: suspend () -> Unit = {}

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

    override suspend fun tryReconfigureExecution(
        expectedRevision: Long,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult {
        reconfigures += expectedRevision to request
        onWrite()
        return reconfigureResult ?: ReconfigureAgentExecutionResult.Updated(
            commitIndex = 1,
            workspace = request.targetCwd,
            runner = AgentRunnerSettings.fresh(request.targetProviderConfig),
        )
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
