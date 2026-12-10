@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.workingdirectory.contract.TargetDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionAcpClientsPort
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

class UnifiedApplicationViewModelTest {
    @Test
    fun newSessionPropagatesProviderCatalogModelConfigAndUnifiedAcpSubmission() = runTest {
        val env = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Local",
            osPlatform = OsPlatform.Macos,
            hostname = "local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val client = AcpClientConfig(
            id = "acp-1",
            name = "Claude",
            environmentId = "env-1",
            environmentName = "Local",
            command = "claude",
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val probedOption = AcpConfigOption(
            id = "mode",
            name = "Mode",
            currentValue = "plan",
            options = listOf(AcpConfigChoice("plan", "Plan"), AcpConfigChoice("code", "Code")),
        )
        val acpPort = object : NewSessionAcpClientsPort {
            override suspend fun listClientConfigs() = listOf(client)
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) =
                client.copy(cachedConfigOptions = listOf(probedOption))
        }
        val providerEntry = ProviderCatalogEntry(
            provider = ProviderSummary(
                id = "prov-1",
                label = "Relay",
                protocol = ProviderProtocol.CodexApi,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.Disabled,
                updatedAt = Instant.fromEpochMilliseconds(0),
            ),
            models = listOf(ModelInfo(OpenAiModelId("gpt-5.4"), "GPT-5.4")),
            catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, 1),
        )
        val draft = FakeDraftPort(
            environments = MutableStateFlow(listOf(env)),
            providerCatalog = MutableStateFlow(listOf(providerEntry)),
        )
        val openedSession = FakePersistedSession(
            agentId = AgentId(42),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/repo"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1", mapOf("mode" to "code"))),
            ),
        )
        val registry = FakeSessionRegistry(mapOf(AgentId(42) to openedSession))
        val factory = DefaultNewSessionViewModelFactory(
            createDraft = { _, _ -> draft },
            models = MutableStateFlow(emptyList()),
            sessions = registry,
            createRuntimeConfiguration = { _, _ -> FakeRuntimeConfiguration() },
            scope = backgroundScope,
            acpClients = acpPort,
        )
        val newSession = factory.create(NewSessionViewModelArguments(initialWorkingDirectory = "/repo", initialEnvironmentId = "env-1"))
        try {
            runCurrent()
            assertTrue(newSession.supportsAcp)
            assertEquals(listOf(providerEntry), newSession.providerCatalog.value)

            newSession.updateModelConfiguration("prov-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.High, ServiceTier.Fast)
            assertEquals("prov-1", (draft.defaults.providerConfig as AgentProviderSelection.Responses).providerId)
            assertEquals(OpenAiModelId("gpt-5.4"), (draft.defaults.providerConfig as AgentProviderSelection.Responses).model)
            assertEquals(ReasoningEffort.High, (draft.defaults.providerConfig as AgentProviderSelection.Responses).reasoningEffort)
            assertEquals(ServiceTier.Fast, (draft.defaults.providerConfig as AgentProviderSelection.Responses).serviceTier)

            val acpTarget = WorkspaceTarget.AcpClient("acp-1", "env-1")
            newSession.selectWorkspace(acpTarget, "/repo")
            runCurrent()
            assertEquals(listOf(probedOption), newSession.acpConfiguration.value?.configOptions)
            newSession.setAcpConfigOverride(acpTarget, "mode", "code")

            val revision = newSession.composer.update("hello acp")
            val created = newSession.submit(revision)
            assertSame(openedSession, created)
            assertEquals("acp-1", draft.lastAcpClientId)
            assertEquals(mapOf("mode" to "code"), draft.lastAcpOverrides)
            assertEquals(emptyMap(), newSession.acpConfiguration.value?.configOverrides)
        } finally {
            newSession.close()
        }
    }

    @Test
    fun openAgentWorkingDirectoryPopupUpgradesRootAgentToTargetDirectoryAndReconfiguresExecution() = runTest {
        val env = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Local",
            osPlatform = OsPlatform.Macos,
            hostname = "local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val acpClient = AcpClientConfig(
            id = "acp-1",
            name = "Claude",
            environmentId = "env-1",
            environmentName = "Local",
            command = "claude",
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        var listCalls = 0
        val acpPort = object : NewSessionAcpClientsPort {
            override suspend fun listClientConfigs(): List<AcpClientConfig> {
                listCalls++
                return listOf(acpClient)
            }
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) = acpClient
        }
        val draft = FakeDraftPort(
            environments = MutableStateFlow(listOf(env, env.copy(environmentId = EnvironmentId("env-2"), displayName = "Remote"))),
            initialDefaults = KodexNewSessionSettings(
                providerConfig = AgentProviderSelection.Responses(
                    providerId = "prov-default",
                    model = OpenAiModelId("gpt-5.4"),
                    reasoningEffort = ReasoningEffort.High,
                    serviceTier = ServiceTier.Fast,
                ),
            ),
        )
        val rootSession = FakePersistedSession(
            agentId = AgentId(1),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/workspace"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(
                        providerId = "prov-existing",
                        model = OpenAiModelId("gpt-5.4"),
                        reasoningEffort = ReasoningEffort.Medium,
                        serviceTier = ServiceTier.Default,
                    ),
                ),
            ),
        )
        val childTab = FakeAgentTab(
            agentId = AgentId(2),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/workspace"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-5.4"))),
            ),
        )
        val registry = FakeSessionRegistry(
            sessions = mapOf(AgentId(1) to rootSession),
            agents = mapOf(AgentId(1) to rootSession, AgentId(2) to childTab),
        )
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                createDraft = { _, _ -> draft },
                models = MutableStateFlow(emptyList()),
                sessions = registry,
                createRuntimeConfiguration = { _, _ -> FakeRuntimeConfiguration() },
                scope = backgroundScope,
                acpClients = acpPort,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
            newSessionArguments = NewSessionViewModelArguments(initialWorkingDirectory = "/workspace", initialEnvironmentId = "env-1"),
            ownerScope = backgroundScope,
        )
        try {
            runCurrent()
            val opened = vm.openSession(AgentId(1))
            val agent = assertNotNull(opened.rootAgent.value) as FakeAgent
            val target = AgentPageActionTarget(opened, agent) { true }
            val beforeCalls = listCalls

            val popup = assertNotNull(vm.openAgentWorkingDirectoryPopup(target))
            runCurrent()
            assertTrue(listCalls > beforeCalls, "Opening root agent workspace picker refreshes ACP workspace targets.")
            val picker = assertIs<TargetDirectoryViewModel>(popup.viewModel)
            assertEquals(WorkspaceTarget.BuiltIn("env-1"), picker.draft.value.selectedTarget)

            // Switch from BuiltIn -> ACP client
            val acpTarget = WorkspaceTarget.AcpClient("acp-1", "env-1")
            picker.chooseTarget(acpTarget)
            assertTrue(picker.select(picker.draft.value, "/acp-cwd"))
            assertEquals("env-1", agent.reconfiguredEnvironmentId)
            assertEquals("/acp-cwd", agent.reconfiguredCwd)
            assertEquals(AgentProviderConfig.Acp("acp-1"), agent.reconfiguredRunner)

            // Now runner is ACP; reopen picker and switch back to BuiltIn
            val popup2 = assertNotNull(vm.openAgentWorkingDirectoryPopup(target))
            val picker2 = assertIs<TargetDirectoryViewModel>(popup2.viewModel)
            assertEquals(acpTarget, picker2.draft.value.selectedTarget)
            picker2.chooseTarget(WorkspaceTarget.BuiltIn("env-1"))
            assertTrue(picker2.select(picker2.draft.value, "/builtin-cwd"))
            assertEquals("/builtin-cwd", agent.reconfiguredCwd)
            val responses = assertIs<AgentProviderConfig.Responses>(agent.reconfiguredRunner)
            assertEquals("prov-default", responses.providerId)
            assertEquals(OpenAiModelId("gpt-5.4"), responses.model)
            assertEquals(ReasoningEffort.High, responses.reasoningEffort)
            assertEquals(ServiceTier.Fast, responses.serviceTier)

            // The child can select its own host without changing the root's configuration.
            val openedChild = vm.openAgent(AgentId(2))
            val childAgent = assertNotNull(openedChild.agent.value)
            val childPopup = assertNotNull(vm.openAgentWorkingDirectoryPopup(AgentPageActionTarget(openedChild, childAgent) { true }))
            val childPicker = assertIs<TargetDirectoryViewModel>(childPopup.viewModel)
            childPicker.chooseTarget(WorkspaceTarget.BuiltIn("env-2"))
            assertTrue(childPicker.select(childPicker.draft.value, "/remote-child"))
            assertEquals(AgentCwd("env-2", "/remote-child"), childAgent.settings.value.cwd)
            assertEquals(AgentCwd("env-1", "/builtin-cwd"), agent.settings.value.cwd)
        } finally {
            vm.shutdown()
        }
    }
}

private class FakeDirectoryPicker(
    initialPath: String,
    override val environmentId: String,
) : DirectoryPickerViewModel {
    override val state = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Ready(
                requestId = 1L,
                requestedDirectory = initialPath,
                directory = initialPath,
                children = emptyList(),
                parentDirectory = null,
                childNames = emptyMap(),
            ),
        ),
    )
    override val effects: Flow<DirectoryPickerEffect> = emptyFlow()
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun updateFilter(query: String) = Unit
    override fun clearFilter() = Unit
    override fun retry() = Unit
    override fun confirm() = Unit
    override fun close() = Unit
}

private class FakeRuntimeConfiguration : RuntimeConfigurationViewModel {
    override val state = MutableStateFlow(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Responses(
                model = OpenAiModelId("gpt-5.4"),
                reasoning = ReasoningEffort.Medium,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
            closed = false,
        ),
    )
    override val controls = MutableStateFlow<List<RuntimeMenuControl>>(emptyList())
    override suspend fun select(selection: RuntimeMenuSelection) = RuntimeConfigurationResult.Applied
    override suspend fun updateModelConfiguration(providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier) =
        RuntimeConfigurationResult.Applied
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
    override fun close() = Unit
}

private class FakeComposer : ComposerViewModel {
    private val mutable = MutableStateFlow(ComposerState(ownerId = ComposerOwnerId("fake")))
    override val state = mutable.asStateFlow()
    override fun update(text: String, cursorOffset: Int): Long {
        val next = mutable.value.revision + 1
        mutable.value = mutable.value.copy(text = text, cursorOffset = cursorOffset, revision = next)
        return next
    }
    override fun clear(expectedRevision: Long): Boolean {
        if (mutable.value.revision != expectedRevision) return false
        mutable.value = mutable.value.copy(text = "", cursorOffset = 0, revision = expectedRevision + 1)
        return true
    }
    override suspend fun submit(expectedRevision: Long) = Unit
    override fun close() { mutable.value = mutable.value.copy(lifecycle = ComposerLifecycle.Closed) }
}

private class FakeDraftPort(
    override val environments: MutableStateFlow<List<EnvironmentDescriptor>>,
    override val providerCatalog: MutableStateFlow<List<ProviderCatalogEntry>> = MutableStateFlow(emptyList()),
    initialDefaults: KodexNewSessionSettings = KodexNewSessionSettings(),
) : NewSessionDraftPort {
    var defaults = initialDefaults
    override val composer = FakeComposer()
    override val environmentId = MutableStateFlow(environments.value.firstOrNull()?.environmentId?.value.orEmpty())
    override val workspace = MutableStateFlow(NewSessionWorkspace(WorkspaceTarget.BuiltIn(environmentId.value), "/workspace"))
    private val mutableSettings = MutableStateFlow(project())
    override val settings = mutableSettings.asStateFlow()
    var lastAcpClientId: String? = null
    var lastAcpOverrides: Map<String, String>? = null

    private fun project() = io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
        cwd = AgentCwd(environmentId.value, workspace.value.directory),
        providerConfig = defaults.providerConfig,
        requestUserInputMode = defaults.requestUserInputMode,
    )

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        defaults = replace(defaults)
        mutableSettings.value = project()
    }

    override fun updateWorkingDirectory(path: String) {
        workspace.value = workspace.value.copy(directory = path)
        mutableSettings.value = project()
    }

    override suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?) {
        workspace.value = NewSessionWorkspace(target, directory ?: workspace.value.directory)
        environmentId.value = target.environmentId
        mutableSettings.value = project()
    }

    override suspend fun <T> submit(expectedRevision: Long, open: suspend (AgentId) -> T): T? {
        composer.clear(expectedRevision)
        return open(AgentId(1))
    }

    override suspend fun <T> submitAcp(
        expectedRevision: Long,
        clientConfigId: String,
        configOverrides: Map<String, String>,
        open: suspend (AgentId) -> T,
    ): T? {
        lastAcpClientId = clientConfigId
        lastAcpOverrides = configOverrides
        composer.clear(expectedRevision)
        return open(AgentId(42))
    }

    override fun close() = composer.close()
}

private class FakeAgent(initialSettings: KodexAgentSettings) : AgentViewModel {
    private val mutableSettings = MutableStateFlow(initialSettings)
    override val settings = mutableSettings.asStateFlow()
    override val models = MutableStateFlow<List<ModelInfo>>(emptyList())
    override val composer = FakeComposer()
    override val history: AgentHistoryViewModel get() = error("Unused")
    override val historyIndex: HistoryIndexViewModel get() = error("Unused")
    override val runtimeConfiguration = FakeRuntimeConfiguration()
    override val requestUserInput: RequestUserInputViewModel get() = error("Unused")
    override val shellSessions: AgentShellSessionRegistry get() = error("Unused")
    override val state = MutableStateFlow<AgentStateValue>(AgentStateValue.AssistantMessage)
    override val running = MutableStateFlow(false)
    override val latestIndex = MutableStateFlow(0)
    override val tokenCount = MutableStateFlow<Long?>(null)
    override val pendingSteer = MutableStateFlow<List<AgentCommit.Steerable>>(emptyList())
    override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
    override val lifecycle = MutableStateFlow(AgentLifecycleState.Open)
    override val environmentId = MutableStateFlow(initialSettings.cwd.environmentId)
    override val workspace = MutableStateFlow<AgentCwd?>(
        initialSettings.cwd,
    )
    override val workspaceSyncState = MutableStateFlow<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced)

    var reconfiguredEnvironmentId: String? = null
    var reconfiguredCwd: String? = null
    var reconfiguredRunner: AgentProviderConfig? = null

    override suspend fun reconfigureExecution(
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): KodexAgentSettings {
        reconfiguredEnvironmentId = targetCwd.environmentId
        reconfiguredCwd = targetCwd.path
        reconfiguredRunner = targetProviderConfig
        val updated = mutableSettings.value.copy(cwd = targetCwd, runner = AgentRunnerSettings.fresh(targetProviderConfig))
        mutableSettings.value = updated
        environmentId.value = targetCwd.environmentId
        workspace.value = targetCwd
        return updated
    }

    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
    override suspend fun submit(content: List<ContentItem>) = Unit
    override fun resume() = Unit
    override fun cancel() = Unit
    override fun clearPending() = Unit
    override fun forceCompact() = Unit
    override suspend fun rename(name: String) = Unit
    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long) = 0L
    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long) = AgentId(0)
    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long) = Unit
    override fun close() = Unit
}

private class FakeAgentTab(
    override val agentId: AgentId,
    initialSettings: KodexAgentSettings,
) : AgentTabViewModel {
    private val backing = FakeAgent(initialSettings)
    override val name = MutableStateFlow(initialSettings.name.ifBlank { "Agent $agentId" })
    override val agent = MutableStateFlow<AgentViewModel?>(backing)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val environmentId = backing.environmentId
    override fun close() = Unit
}

private class FakePersistedSession(
    override val agentId: AgentId,
    initialSettings: KodexAgentSettings,
) : PersistedSessionViewModel {
    private val backing = FakeAgent(initialSettings)
    override val name = MutableStateFlow(initialSettings.name.ifBlank { "Session $agentId" })
    override val settings = backing.settings
    override val models = backing.models
    override val rootAgent = MutableStateFlow<AgentViewModel?>(backing)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val environmentId = backing.environmentId
    override suspend fun updateModel(model: OpenAiModelId) = backing.updateModel(model)
    override suspend fun updateWorkingDirectory(workingDirectory: String) = backing.updateWorkingDirectory(workingDirectory)
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = backing.updateReasoningEffort(reasoningEffort)
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = backing.updateServiceTier(serviceTier)
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = backing.updateRequestUserInputMode(mode)
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) =
        backing.updateModelConfiguration(model, reasoningEffort, serviceTier)
    override suspend fun rename(name: String) { this.name.value = name }
    override suspend fun readCreatedAt(): Instant? = null
    override suspend fun readUpdatedAt(): Instant? = null
    override suspend fun shutdown() = Unit
    override fun close() = Unit
}

private class FakeSessionRegistry(
    private val sessions: Map<AgentId, PersistedSessionViewModel>,
    private val agents: Map<AgentId, AgentTabViewModel> = sessions,
) : PersistedSessionViewModelRegistry {
    override suspend fun open(rootAgentId: AgentId) = sessions.getValue(rootAgentId)
    override suspend fun openAgent(agentId: AgentId) = agents.getValue(agentId)
    override suspend fun releaseAgent(target: AgentTabViewModel) = Unit
    override suspend fun release(rootAgentId: AgentId) = Unit
    override suspend fun archive(rootAgentId: AgentId) = Unit
    override suspend fun unarchive(rootAgentId: AgentId) = Unit
    override suspend fun delete(rootAgentId: AgentId) = true
    override suspend fun shutdown() = Unit
}
