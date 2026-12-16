package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.LocalBrowserEditorSendHint
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionAcpClientsPort
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.ModelInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlin.test.*

val offscreenNewSessionTest by testSuite {
    test("one Hero submits both kinds and Select workspace commits only the workspace without losing the draft") {
        runtimeScene { ports, runtime, owner ->
            val agent = pageAgent("unified-draft", runtime, owner)
            val builtIn = "desktop-id"
            val remote = "laptop-id"
            val location = MutableStateFlow(AgentCwd(builtIn, "/project"))
            val builtInResult = object : NavigationAgentTab(42, "Created locally", NavigationAgent()) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
            }.also { it.agent.value = null }
            val acpResult = object : NavigationAgentTab(43, "Created via ACP", NavigationAgent()) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
            }.also { it.agent.value = null }
            val commits = mutableListOf<AgentCwd>()
            val nativePrompts = mutableListOf<String>()
            val acpSubmissions = mutableListOf<Triple<String, Map<String, String>, String>>()
            val submittedRevisions = mutableListOf<Long>()
            val finishBuiltInSubmit = CompletableDeferred<Unit>()
            val probe = CompletableDeferred<List<AcpConfigOption>>()
            val acpClients = linkedMapOf(
                "same-host" to newSessionAcpClient("same-host", "Local client", "desktop-id"),
                "remote" to newSessionAcpClient("remote", "Remote client", "laptop-id", defaults = mapOf("model" to "fast")),
                "spare" to newSessionAcpClient("spare", "Spare", "desktop-id", online = false),
            )
            val acpPort = object : NewSessionAcpClientsPort {
                override fun reportFailure(failure: Throwable) = throw failure
                override suspend fun listClientConfigs(): List<AcpClientConfig> = acpClients.values.toList()
                override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String): AcpClientConfig {
                    val existing = checkNotNull(acpClients[clientConfigId])
                    val probed = probe.await()
                    return existing.copy(cachedConfigOptions = probed).also { acpClients[clientConfigId] = it }
                }
            }
            val registry = object : AgentTabRegistry {
                override suspend fun open(rootAgentId: AgentId): AgentTabViewModel = when (rootAgentId) {
                    builtInResult.agentId -> builtInResult
                    acpResult.agentId -> acpResult
                    else -> error("Unexpected agentId $rootAgentId")
                }
                override suspend fun openAgent(agentId: AgentId): Nothing = error("Unexpected openAgent")
                override suspend fun openImmediate(agentId: AgentId): AgentTabViewModel = open(agentId)
                override suspend fun dormant(agentId: AgentId): Nothing = error("Unexpected dormant")
                override suspend fun refreshDormant(tabs: List<AgentTabViewModel>): Nothing = error("Unexpected refreshDormant")
                override suspend fun releaseAgent(target: AgentTabViewModel) = error("Unexpected releaseAgent")
                override suspend fun release(rootAgentId: AgentId) = error("Unexpected release")
                override suspend fun archiveSession(rootAgentId: AgentId) = error("Unexpected archiveSession")
                override suspend fun unarchiveSession(rootAgentId: AgentId) = error("Unexpected unarchiveSession")
                override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = error("Unexpected completeAgent")
                override suspend fun reopenAgent(agentId: AgentId) = error("Unexpected reopenAgent")
                override suspend fun delete(rootAgentId: AgentId): Nothing = error("Unexpected delete")
                override suspend fun shutdown() = Unit
            }
            val submission = Mutex()
            val draft = object : NewSessionDraftPort {
                override val settings = MutableStateFlow(NewSessionDraftSettings(
                    cwd = location.value,
                    providerSelection = DraftProviderSelection.Selected(
                        when (val config = agent.settings.value.runner.providerConfig) {
                            is AgentProviderConfig.Acp -> config
                            is AgentProviderConfig.Responses -> config.toSelection()
                        },
                    ),
                ))
                override val composer = agent.composer
                override val providerCatalog = ports.providerCatalog
                override val environmentId = MutableStateFlow(builtIn)
                override val environments = MutableStateFlow(listOf(
                    newSessionEnvironment("desktop-id", EnvironmentStatus.Online, "Desktop"),
                    newSessionEnvironment("laptop-id", EnvironmentStatus.Online, "Laptop"),
                    newSessionEnvironment("offline", EnvironmentStatus.Offline, "Offline host"),
                ))
                override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
                    val pair = AgentCwd(environmentId, path)
                    commits += pair
                    location.value = pair
                    environmentId.let { this.environmentId.value = it }
                    settings.value = settings.value.copy(cwd = pair,
                        providerSelection = if (settings.value.providerConfig is AgentProviderConfig.Acp) {
                            DraftProviderSelection.Unselected
                        } else settings.value.providerSelection)
                }
                override suspend fun <F> editDefaults(select: (KodexNewSessionSettings) -> F,
                    replace: (KodexNewSessionSettings) -> KodexNewSessionSettings) = error("Unexpected defaults edit")
                override fun updateWorkingDirectory(path: String) = error("Use the atomic workspace action")
                override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) {
                    check(settings.value.cwd == expectedCwd)
                    settings.value = settings.value.copy(
                        providerSelection = DraftProviderSelection.Selected(
                            when (configuration) {
                                is AgentProviderConfig.Acp -> configuration
                                is AgentProviderConfig.Responses -> configuration.toSelection()
                            },
                        ),
                    )
                }
                override suspend fun <T> submit(
                    expectedRevision: Long,
                    canUseAcp: (AgentCwd, AgentProviderConfig.Acp) -> Boolean,
                    open: suspend (AgentId) -> T,
                ): T? {
                    if (!submission.tryLock()) return null
                    try {
                        val input = composer.state.value
                        if (input.revision != expectedRevision || input.text.isBlank()) return null
                        val snapshot = settings.value
                        val cwd = snapshot.cwd ?: return null
                        val selected = snapshot.providerConfig ?: return null
                        val result = if (selected is AgentProviderConfig.Acp) {
                            if (!canUseAcp(cwd, selected)) return null
                            acpSubmissions += Triple(selected.clientConfigId, selected.configOverrides, input.text.trim())
                            acpResult.agentId
                        } else {
                            nativePrompts += input.text.trim()
                            finishBuiltInSubmit.await()
                            builtInResult.agentId
                        }
                        val tab = open(result)
                        composer.clear(expectedRevision)
                        return tab
                    } finally {
                        submission.unlock()
                    }
                }
                override fun close() = Unit
            }
            val model = DefaultNewSessionViewModelFactory(
                { _, _ -> draft },
                MutableStateFlow(ports.providerCatalog.value.flatMap { it.models }),
                registry,
                owner,
                acpPort,
            ).create(NewSessionViewModelArguments())
            model.composer.update("", 0)
            val settings = RootSettingsFixture(owner)
            val app = object : NavigationApplication(emptyList()) {
                override val newSession = model
                override val newSessionSubmitting = MutableStateFlow(false)
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override suspend fun openWorkingDirectoryPopup(target: ExecutionSettingsEditor): ApplicationPopupState.WorkingDirectory {
                    assertSame(model, target)
                    val current = location.value
                    val picker = createWorkspaceDirectoryViewModel(
                        current.environmentId, current.path, model.environments, true,
                        { path, env -> newSessionWebPicker(owner, path, env) }, model::updateEnvironmentAndDirectory,
                    )
                    return ApplicationPopupState.WorkingDirectory(picker).also { popup.value = it }
                }
                override suspend fun openSettingsPopup(target: AgentTabViewModel?, initialPage: SettingsPage): ApplicationPopupState.Settings {
                    assertNull(target)
                    return ApplicationPopupState.Settings(null, settings.root).also { popup.value = it }
                }
                override fun dismissPopup(expected: ApplicationPopupState.Open) = popup.compareAndSet(expected, ApplicationPopupState.Closed)
                override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
                    newSessionSubmitting.value = true
                    try {
                        submittedRevisions += expectedRevision
                        val created = model.submit(expectedRevision) ?: return null
                        val tab = ApplicationTab.BuiltInAgent(created)
                        val tabs = navigation.value.tabs + tab
                        navigation.value = navigation.value.copy(tabs = tabs, selection = ApplicationTabSelection.SelectedTab(tabs.lastIndex))
                        return tab
                    } finally {
                        newSessionSubmitting.value = false
                    }
                }
            }
            val prefs = TestSidebarPreferences(SidebarSettings())
            val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
            val editor = DraftRasterEditor()
            val scene = OffscreenScene.create(width = 1100, height = 760) {
                WithUiRenderer(editor) {
                    ComposeApplicationScreen(app, newLineKey, prefs, { throw it }, { false })
                }
            }
            val localTrigger = "Working directory: Desktop:/project"
            val remoteTrigger = "Working directory: Laptop:/laptop-id/home/review"
            fun sendDisabled(): Boolean {
                val action = scene.nodes().first { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        (sequenceOf(node) + node.children.asSequence()).any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Send" } == true
                        }
                }
                return action.config.getOrNull(SemanticsProperties.Disabled) != null
            }
            fun hasBuiltInOptions() = scene.nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith("Runtime: ") }
            }
            suspend fun openLocalChoices() {
                scene.clickDescription(localTrigger)
                scene.settle { scene.hasDescription("Target environment: Desktop") && scene.hasText("Select workspace") }
                scene.clickDescription("Target environment: Desktop")
                scene.settle { scene.hasText("Laptop (Linux)") && scene.hasText("Offline host (Offline)") }
                assertFalse(scene.hasText("Laptop (Remote client)"))
            }
            try {
                scene.settle {
                    scene.hasDescription(localTrigger) && scene.hasText("Start a new session") &&
                        hasBuiltInOptions() && editor.current != null
                }
                assertTrue(scene.hasDescription("New session configuration"))
                val editorBottom = scene.text("Draft: ").boundsInWindow.bottom
                assertTrue(scene.descriptionNode("Session settings").boundsInWindow.top >= editorBottom)
                assertTrue(scene.descriptionNode(localTrigger).boundsInWindow.top >= editorBottom)
                val emptyDraft = assertNotNull(editor.current)
                assertEquals(SubmitKey.Enter, emptyDraft.submitKey)
                assertTrue(sendDisabled())
                scene.click("Send")
                emptyDraft.submit()
                scene.settle { true }
                assertTrue(submittedRevisions.isEmpty())
                assertTrue(nativePrompts.isEmpty())
                assertTrue(acpSubmissions.isEmpty())
                assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)

                val whitespace = " \n "
                model.composer.update(whitespace, whitespace.length)
                scene.settle { scene.hasText("Draft: $whitespace") && sendDisabled() }
                assertNotNull(editor.current).submit()
                scene.settle { true }
                assertTrue(submittedRevisions.isEmpty())
                val padded = " \n first message \n "
                val builtInRev = model.composer.update(padded, padded.length)
                scene.settle { scene.hasText("Draft: $padded") && !sendDisabled() }
                val builtInDraft = assertNotNull(editor.current)
                assertEquals(SubmitKey.Enter, builtInDraft.submitKey)
                scene.click("Send")
                scene.settle { nativePrompts.size == 1 && editor.current?.readOnly == true && sendDisabled() }
                val lockedDraft = assertNotNull(editor.current)
                assertNull(lockedDraft.onChange("late edit", 9))
                assertEquals(padded, model.composer.state.value.text)
                scene.click("Send")
                builtInDraft.submit()
                scene.settle { true }
                assertEquals(listOf(builtInRev), submittedRevisions)
                assertEquals(listOf("first message"), nativePrompts)
                finishBuiltInSubmit.complete(Unit)
                scene.settle { scene.hasText("Created locally") && !scene.hasText("Start a new session") }
                assertEquals(listOf("first message"), nativePrompts)
                scene.clickDescription("New session")
                scene.settle { scene.hasText("Start a new session") }
                val input = "Two lines\nof draft"
                val acpRev = model.composer.update(input, 4)
                scene.settle { scene.hasText("Draft: $input") }
                val beforeToggle = model.composer.state.value
                newLineKey.value = NewLineKey.Enter
                scene.settle { editor.current?.submitKey == SubmitKey.CtrlEnter }
                val afterToggle = assertNotNull(editor.current)
                assertEquals(input, afterToggle.text)
                assertEquals(4, afterToggle.cursorOffset)
                assertEquals(beforeToggle, model.composer.state.value)
                assertFalse(scene.hasText("New ACP"))
                assertFalse(scene.hasText("Laptop (Remote client)"))

                val onlineSnapshot = draft.settings.value
                draft.settings.value = onlineSnapshot.copy(providerSelection = DraftProviderSelection.Unselected)
                scene.settle { scene.hasText(SelectProviderToSend) && scene.hasDescription("Runtime: Select provider") }
                assertTrue(sendDisabled())
                afterToggle.submit()
                assertEquals(listOf(builtInRev), submittedRevisions)
                assertEquals(beforeToggle, model.composer.state.value)
                draft.settings.value = onlineSnapshot
                scene.settle { scene.hasDescription(localTrigger) && scene.hasText("Draft: $input") }

                openLocalChoices()
                scene.click("Offline host (Offline)")
                assertTrue(scene.hasDescription("Target environment: Desktop"))
                scene.click("Laptop (Linux)")
                scene.settle { scene.hasDescription("Target environment: Laptop") && scene.hasText("/laptop-id/home") }
                assertTrue(commits.isEmpty())
                scene.click("Cancel")
                scene.settle { !scene.hasText("Select workspace") && scene.hasDescription(localTrigger) }

                openLocalChoices()
                scene.click("Laptop (Linux)")
                scene.settle { scene.hasText("review/") && scene.hasText("/laptop-id/home") }
                assertTrue(commits.isEmpty())
                scene.key(Key.R)
                scene.settle { scene.hasText("Filter: r") }
                scene.key(Key.Enter)
                scene.settle { scene.hasText("/laptop-id/home/review") && scene.hasText("Filter: type letters") }
                assertTrue(commits.isEmpty())
                scene.click("Select")
                scene.settle { scene.hasDescription(remoteTrigger) && hasBuiltInOptions() }
                assertEquals(listOf(AgentCwd(remote, "/laptop-id/home/review")), commits)
                assertTrue(scene.hasText("Draft: $input"))
                val runtimeLabel = scene.nodes().flatMap {
                    it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }.first { it.startsWith("Runtime: ") }
                scene.clickDescription(runtimeLabel)
                scene.settle { scene.hasText("Remote client") }
                assertFalse(scene.hasText("Local client"))
                scene.click("Remote client")
                scene.settle {
                    scene.nodes().flatMap {
                        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    }.any { it == "Runtime: Remote client" }
                }
                assertEquals("Online", scene.descriptionNode(remoteTrigger).config.getOrNull(SemanticsProperties.StateDescription))
                probe.complete(newSessionAcpOptions)
                scene.settle {
                    scene.nodes().flatMap {
                        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    }.any { it.startsWith("Runtime: Remote client / Fast Brief") }
                }
                model.runtimeConfiguration.select(RuntimeMenuSelection.AcpConfiguration("remote", mapOf("model" to "fast", "style" to "full")))
                scene.settle("ACP style override") {
                    scene.nodes().flatMap {
                        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    }.any { it.startsWith("Runtime: Remote client / Fast Full") }
                }
                val acpDraft = assertNotNull(editor.current)
                assertEquals(SubmitKey.CtrlEnter, acpDraft.submitKey)
                acpDraft.submit()
                scene.settle("ACP editor callback") { submittedRevisions.size == 2 }
                scene.settle("ACP submission") { acpSubmissions.isNotEmpty() }
                scene.settle("ACP tab opens") { scene.hasText("Created via ACP") && !scene.hasText("Start a new session") }
                assertEquals(listOf(Triple("remote", mapOf("model" to "fast", "style" to "full"), input)), acpSubmissions)
                assertEquals(listOf(builtInRev, acpRev), submittedRevisions)
            } finally {
                scene.close()
                settings.root.close()
                model.close()
                agent.closeFixture()
            }
        }
    }
}

private class DraftRasterEditor : UiRenderer by BrowserUiRenderer {
    data class Draft(
        val text: String,
        val cursorOffset: Int,
        val submitKey: SubmitKey,
        val readOnly: Boolean,
        val onChange: (String, Int) -> Long?,
        val onSubmit: (String, Int) -> Unit,
    ) {
        fun submit() = onSubmit(text, cursorOffset)
    }

    var current: Draft? = null
        private set

    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?, onSubmit: (String, Int) -> Unit,
        label: String, enabled: Boolean, readOnly: Boolean, autoFocus: Boolean, multiline: Boolean,
        maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) {
        assertTrue(multiline)
        assertEquals(6, maximumLines)
        assertTrue(LocalBrowserEditorSendHint.current)
        SideEffect { current = Draft(text, cursorOffset, submitKey, readOnly, onChange, onSubmit) }
        DisposableEffect(Unit) { onDispose { current = null } }
        androidx.compose.material3.Text("Draft: $text")
    }
}

private val newSessionAcpOptions = listOf(
    AcpConfigOption(
        id = "model",
        name = "Model",
        type = "select",
        currentValue = "default",
        options = listOf(AcpConfigChoice("default", "Default"), AcpConfigChoice("fast", "Fast")),
    ),
    AcpConfigOption(
        id = "style",
        name = "Style",
        type = "select",
        currentValue = "brief",
        options = listOf(AcpConfigChoice("brief", "Brief"), AcpConfigChoice("full", "Full")),
    ),
)

private fun newSessionAcpClient(
    id: String,
    name: String,
    environmentId: String,
    defaults: Map<String, String> = emptyMap(),
    online: Boolean = true,
) = AcpClientConfig(
    id = id,
    name = name,
    environmentId = environmentId,
    environmentName = environmentId,
    command = "agy",
    args = emptyList(),
    defaults = defaults,
    online = online,
    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
)

private fun newSessionEnvironment(id: String, status: EnvironmentStatus, displayName: String) =
    EnvironmentDescriptor(
        environmentId = EnvironmentId(id),
        displayName = displayName,
        osPlatform = OsPlatform.Linux,
        hostname = "$id.local",
        status = status,
    )

private fun newSessionWebPicker(owner: CoroutineScope, path: String?, envId: String): DirectoryPickerViewModel {
    val home = "/$envId/home"
    val initial = path?.takeIf(String::isNotBlank) ?: home
    val browser = object : DirectoryPickerBrowser {
        override suspend fun load(directory: String): DirectoryListResult {
            val review = "$home/review"
            return when (directory) {
                "~", home -> DirectoryListResult.Directories(
                    directory = home,
                    parentDirectory = "/$envId",
                    children = listOf(BackendChildDirectory(review, "review")),
                )
                review -> DirectoryListResult.Directories(
                    directory = review,
                    parentDirectory = home,
                    children = emptyList(),
                )
                else -> DirectoryListResult.Directories(
                    directory = directory,
                    parentDirectory = home,
                    children = emptyList(),
                )
            }
        }
        override suspend fun validate(directory: String): DirectoryValidationResult =
            DirectoryValidationResult.Directory(directory)
    }
    return createDirectoryPickerViewModel(initial, object : DirectoryPickerDependencies {
        override val browser: DirectoryPickerBrowser = browser
    }, owner)
}
