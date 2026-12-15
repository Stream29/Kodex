package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesState
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceDialogToken
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceSettingsState
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceSettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsState
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.hooksettings.HookDialogToken
import io.github.stream29.kodex.app.hooksettings.HookEditorDraft
import io.github.stream29.kodex.app.hooksettings.HookSettingsState
import io.github.stream29.kodex.app.hooksettings.HookSettingsViewModel
import io.github.stream29.kodex.app.mcpsettings.McpDialogToken
import io.github.stream29.kodex.app.mcpsettings.McpEditorDraft
import io.github.stream29.kodex.app.mcpsettings.McpManualAuthorization
import io.github.stream29.kodex.app.mcpsettings.McpSettingsEffect
import io.github.stream29.kodex.app.mcpsettings.McpSettingsState
import io.github.stream29.kodex.app.mcpsettings.McpSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.AcpClientEditorDraft
import io.github.stream29.kodex.app.providerssettings.AddApiKeyDraft
import io.github.stream29.kodex.app.providerssettings.CompactionStrategyKind
import io.github.stream29.kodex.app.providerssettings.ConnectionDraft
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsState
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.RuleDraft
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsState
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.*

val settingsViewModelTest by testSuite {
    test("initial Providers page activates providersSettings once and leaving hides it") {
        val events = mutableListOf<String>()
        val global = StubGlobalSettingsViewModel(events)
        val session = StubSessionSettingsViewModel(events)
        val defaults = StubNewSessionSettingsViewModel(events)
        val vm = createSettingsViewModel(SettingsPage.Providers, global, session, defaults)
        try {
            assertEquals(SettingsPage.Providers, vm.selectedPage.value)
            assertEquals(listOf("providers:show"), events)
            vm.selectPage(SettingsPage.Providers) // same page no-op
            assertEquals(listOf("providers:show"), events)
            vm.selectPage(SettingsPage.NewSession)
            assertEquals(listOf("providers:show", "providers:hide"), events)
            vm.selectPage(SettingsPage.Providers)
            assertEquals(listOf("providers:show", "providers:hide", "providers:show"), events)
            vm.close()
            for (page in SettingsPage.entries) vm.selectPage(page)
            assertEquals(SettingsPage.Providers, vm.selectedPage.value)
        } finally {
            vm.close()
        }
    }

    test("close attempts children in order Access -> global -> session -> defaults and propagates last failure") {
        val events = mutableListOf<String>()
        val globalFailure = IllegalStateException("global disposal")
        val sessionFailure = CancellationException("session disposal")
        val defaultsFailure = IllegalArgumentException("defaults disposal")
        val global = StubGlobalSettingsViewModel(events, closeFailure = globalFailure)
        val session = StubSessionSettingsViewModel(events, closeFailure = sessionFailure)
        val defaults = StubNewSessionSettingsViewModel(events, closeFailure = defaultsFailure)
        val vm = createSettingsViewModel(SettingsPage.General, global, session, defaults)

        assertSame(defaultsFailure, assertFailsWith<IllegalArgumentException> { vm.close() })
        assertEquals(listOf("global:close", "session:close", "defaults:close"), events)
        vm.close()
        vm.selectPage(SettingsPage.Providers)
        assertEquals(listOf("global:close", "session:close", "defaults:close"), events)
        assertEquals(SettingsPage.General, vm.selectedPage.value)
    }

    test("navigation hides only the leaving page child") {
        val events = mutableListOf<String>()
        val global = StubGlobalSettingsViewModel(events)
        val session = StubSessionSettingsViewModel(events)
        val defaults = StubNewSessionSettingsViewModel(events)
        val vm = createSettingsViewModel(SettingsPage.General, global, session, defaults)
        try {
            vm.selectPage(SettingsPage.ContextSources)
            vm.selectPage(SettingsPage.Providers)
            vm.selectPage(SettingsPage.CurrentSession)
            vm.selectPage(SettingsPage.Hooks)
            vm.selectPage(SettingsPage.Mcp)
            vm.selectPage(SettingsPage.NewSession)
            assertEquals(
                listOf(
                    "context:hide",
                    "providers:show",
                    "providers:hide",
                    "session:hide",
                    "hooks:hide",
                    "frontendHooks:hide",
                    "mcp:hide",
                ),
                events,
            )
        } finally {
            vm.close()
        }
    }
}

private class StubGlobalSettingsViewModel(
    private val events: MutableList<String>,
    private val closeFailure: Throwable? = null,
) : GlobalSettingsViewModel {
    override val contextSourceSettings = object : ContextSourceSettingsViewModel {
        override val state = MutableStateFlow(ContextSourceSettingsState(AgentContextSourceSettings()))
        override fun setBuiltInEnabled(source: BuiltInContextSource, enabled: Boolean) = Unit
        override fun add() = Unit
        override fun updateDraft(token: ContextSourceDialogToken, path: String) = Unit
        override fun save(token: ContextSourceDialogToken) = Unit
        override fun setCustomEnabled(path: String, enabled: Boolean) = Unit
        override fun removeCustom(path: String) = Unit
        override fun dismiss(token: ContextSourceDialogToken) = Unit
        override fun hidePage() { events += "context:hide" }
        override fun dismissFailure() = Unit
        override fun close() = Unit
    }
    override val sessionTitleSettings = object : SessionTitleSettingsViewModel {
        override val state = MutableStateFlow(
            SessionTitleSettingsState(
                effectiveModel = OpenAiModelId("gpt-6-luna"),
                modelOptions = listOf(OpenAiModelId("gpt-6-luna")),
                reasoningEffort = ReasoningEffort.Low,
            ),
        )
        override fun setProviderId(providerId: String?) = Unit
        override fun setModel(model: OpenAiModelId) = Unit
        override fun setReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
        override fun dismissFailure() = Unit
        override fun close() = Unit
    }
    override val applicationPreferences = object : ApplicationPreferencesViewModel {
        override val state = MutableStateFlow(ApplicationPreferencesState(36, 36, NewLineKey.ShiftEnter))
        override fun setLeftWidth(columns: Int) = Unit
        override fun setRightWidth(columns: Int) = Unit
        override fun setNewLineKey(newLineKey: NewLineKey) = Unit
        override fun setSubmitKey(submitKey: SubmitKey) = Unit
        override fun dismissFailure() = Unit
        override fun close() = Unit
    }
    override val providersSettings = object : ProvidersSettingsViewModel {
        override val state = MutableStateFlow(ProvidersSettingsState())
        override val usageReset: StateFlow<UsageResetViewModel?> = MutableStateFlow(null)
        override fun showPage() { events += "providers:show" }
        override fun hidePage() { events += "providers:hide" }
        override fun openProviderDetail(providerId: String) = Unit
        override fun openAcpClientDetail(clientId: String) = Unit
        override fun refreshAcpClientUsage(clientId: String) = Unit
        override fun navigateToOverview() = Unit
        override fun handleEscape(): Boolean = false
        override fun dismissDialog(token: Long) = Unit
        override fun reloadDialog(token: Long) = Unit
        override fun dismissDetailError() = Unit
        override fun setShowAllEffectiveModels(showAll: Boolean) = Unit
        override fun requestAddChatGptOAuth(label: String?) = Unit
        override fun requestReloginProvider(providerId: String) = Unit
        override fun openAddApiKey(protocol: ProviderProtocol) = Unit
        override fun updateAddApiKeyDraft(token: Long, transform: (AddApiKeyDraft) -> AddApiKeyDraft) = Unit
        override fun saveAddApiKey(token: Long) = Unit
        override fun openEditConnection(providerId: String) = Unit
        override fun updateConnectionDraft(token: Long, transform: (ConnectionDraft) -> ConnectionDraft) = Unit
        override fun saveConnectionDraft(token: Long) = Unit
        override fun openEditImageModel(providerId: String) = Unit
        override fun updateImageModelDraft(token: Long, imageModel: String) = Unit
        override fun saveImageModel(token: Long) = Unit
        override fun toggleProviderCapability(providerId: String, capability: ProviderCapability, enabled: Boolean) = Unit
        override fun setProviderCompactionKind(providerId: String, kind: CompactionStrategyKind) = Unit
        override fun setProviderSummaryModel(providerId: String, model: OpenAiModelId?) = Unit
        override fun setProviderCompactionStrategy(providerId: String, strategy: ProviderCompactionStrategy) = Unit
        override fun testProviderConnection(providerId: String) = Unit
        override fun refreshProviderModels(providerId: String) = Unit
        override fun refreshProviderUsage(providerId: String) = Unit
        override fun requestProviderUsageReset(providerId: String) = Unit
        override fun dismissUsageReset() = Unit
        override fun openAddExtraModel(providerId: String) = Unit
        override fun updateAddExtraModelDraft(token: Long, modelId: String) = Unit
        override fun saveAddExtraModel(token: Long) = Unit
        override fun removeExtraModelId(providerId: String, modelId: OpenAiModelId) = Unit
        override fun openAddRule(providerId: String) = Unit
        override fun openEditRule(providerId: String, ruleIndex: Int) = Unit
        override fun updateRuleDraft(token: Long, transform: (RuleDraft) -> RuleDraft) = Unit
        override fun saveRuleDraft(token: Long) = Unit
        override fun moveRuleInDialog(token: Long, delta: Int) = Unit
        override fun removeRuleInDialog(token: Long) = Unit
        override fun requestDeleteProvider(providerId: String) = Unit
        override fun confirmDeleteProvider(token: Long) = Unit
        override fun refreshAcpClients() = Unit
        override fun openAddAcpClient(defaultEnvironmentId: String?) = Unit
        override fun openEditAcpClient(clientId: String) = Unit
        override fun updateAcpClientDraft(token: Long, transform: (AcpClientEditorDraft) -> AcpClientEditorDraft) = Unit
        override fun saveAcpClientDraft(token: Long) = Unit
        override fun probeAcpClientOptions(clientId: String) = Unit
        override fun requestDeleteAcpClient(clientId: String) = Unit
        override fun confirmDeleteAcpClient(token: Long) = Unit
        override fun setWebSearchProvider(providerId: String?) = Unit
        override fun setImageProvider(providerId: String?) = Unit
        override fun close() = Unit
    }
    override val mcpSettings = object : McpSettingsViewModel {
        override val state = MutableStateFlow(McpSettingsState(emptyList()))
        override val effects: Flow<McpSettingsEffect> = emptyFlow()
        override fun manualAuthorizations(): List<McpManualAuthorization> = emptyList()
        override fun add() = Unit
        override fun details(serverName: String) = Unit
        override fun edit(token: McpDialogToken) = Unit
        override fun requestDelete(token: McpDialogToken) = Unit
        override fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft) = Unit
        override fun save(token: McpDialogToken, environments: List<EnvironmentDescriptor>) = Unit
        override fun confirmDelete(token: McpDialogToken) = Unit
        override fun setEnabled(token: McpDialogToken, enabled: Boolean) = Unit
        override fun reconnect(token: McpDialogToken) = Unit
        override fun logout(token: McpDialogToken) = Unit
        override fun login(token: McpDialogToken) = Unit
        override fun cancelLogin(token: McpDialogToken) = Unit
        override fun dismiss(token: McpDialogToken) = Unit
        override fun hidePage() { events += "mcp:hide" }
        override fun close() = Unit
    }
    override val hookSettings = stubHook("hooks:hide")
    override val frontendErrorHooks = stubHook("frontendHooks:hide")
    override val environmentSettings = object : EnvironmentSettingsViewModel {
        override val state = MutableStateFlow(EnvironmentSettingsState(emptyList()))
        override val environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList())
        override fun details(environmentId: EnvironmentId) = Unit
        override fun edit(token: String) = Unit
        override fun updateDisplayName(token: String, displayName: String) = Unit
        override fun save(token: String) = Unit
        override fun requestDelete(token: String) = Unit
        override fun confirmDelete(token: String) = Unit
        override fun connect() = Unit
        override fun updateConnectDisplayName(token: String, displayName: String) = Unit
        override fun setConnectForeground(token: String, foreground: Boolean) = Unit
        override fun generateConnectCommand(token: String) = Unit
        override fun refreshShells(token: String) = Unit
        override fun setDefaultShell(token: String, shellName: String?) = Unit
        override fun addShell(token: String) = Unit
        override fun editShell(token: String, shellName: String) = Unit
        override fun updateShellDraft(token: String, transform: (EnvironmentShellDraft) -> EnvironmentShellDraft) = Unit
        override fun saveShell(token: String) = Unit
        override fun requestDeleteShell(token: String, shellName: String) = Unit
        override fun confirmDeleteShell(token: String) = Unit
        override fun dismiss(token: String) = Unit
        override fun hidePage() = Unit
        override fun close() = Unit
    }
    override val effects: Flow<GlobalSettingsEffect> = emptyFlow()
    override val operationFailure = MutableStateFlow<io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure?>(null)
    override fun dismissOperationFailure() = Unit
    override fun close() {
        events += "global:close"
        closeFailure?.let { throw it }
    }

    private fun stubHook(hideEvent: String) = object : HookSettingsViewModel {
        override val state = MutableStateFlow(HookSettingsState(emptyList()))
        override fun add() = Unit
        override fun details(name: String) = Unit
        override fun edit(token: HookDialogToken) = Unit
        override fun requestDelete(token: HookDialogToken) = Unit
        override fun updateDraft(token: HookDialogToken, update: (HookEditorDraft) -> HookEditorDraft) = Unit
        override fun save(token: HookDialogToken) = Unit
        override fun confirmDelete(token: HookDialogToken) = Unit
        override fun dismiss(token: HookDialogToken) = Unit
        override fun hidePage() { events += hideEvent }
        override fun close() = Unit
    }
}

private class StubSessionSettingsViewModel(
    private val events: MutableList<String>,
    private val closeFailure: Throwable? = null,
) : SessionSettingsViewModel {
    override val state = MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Unavailable)
    override val rename = MutableStateFlow<SessionSettingsRename?>(null)
    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) = Unit
    override fun requestRename(expectedRevision: Long) = Unit
    override fun dismissRename(expected: SessionSettingsRename) = false
    override fun hidePage() { events += "session:hide" }
    override fun close() {
        events += "session:close"
        closeFailure?.let { throw it }
    }
}

private class StubNewSessionSettingsViewModel(
    private val events: MutableList<String>,
    private val closeFailure: Throwable? = null,
) : NewSessionSettingsViewModel {
    private val defaults = KodexNewSessionSettings()
    override val state = MutableStateFlow(
        NewSessionSettingsState(revision = 0, settings = defaults, modelOptions = listOf((defaults.providerConfig as AgentProviderSelection.Responses).model)),
    )
    override fun selectAcpClient(expectedRevision: Long, clientConfigId: String) = Unit
    override fun hidePage() = Unit
    override fun updateProvider(expectedRevision: Long, providerId: String?) = Unit
    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) = Unit
    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) = Unit
    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) = Unit
    override fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode) = Unit
    override fun dismissOperationFailure() = Unit
    override fun close() {
        events += "defaults:close"
        closeFailure?.let { throw it }
    }
}
