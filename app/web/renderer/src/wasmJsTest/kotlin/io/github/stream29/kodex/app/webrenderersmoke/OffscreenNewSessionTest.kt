package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.workingdirectory.createTargetDirectoryViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenNewSessionTest by testSuite {
    test("one Hero submits both kinds and Select directory commits target and cwd together without losing the draft") {
        runtimeScene { ports, runtime, owner ->
            val agent = pageAgent("unified-draft", runtime, owner)
            val builtIn = WorkspaceTarget.BuiltIn("desktop-id")
            val remote = WorkspaceTarget.AcpClient("remote", "laptop-id")
            val location = MutableStateFlow(NewSessionWorkspace(builtIn, "/project"))
            val builtInResult = object : NavigationSession(42, "Created locally", NavigationAgent()) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
            }.also { it.rootAgent.value = null }
            val acpResult = AcpTabProbe()
            val commits = mutableListOf<NewSessionWorkspace>()
            val nativePrompts = mutableListOf<String>()
            val submittedRevisions = mutableListOf<Long>()
            val probe = CompletableDeferred<List<AcpConfigOption>>()
            val business = AcpWebBusiness().apply {
                clients["same-host"] = acpClient("same-host", "Local client")
                clients["remote"] = acpClient("remote", "Remote client", defaults = mapOf("model" to "fast"))
                    .copy(environmentId = "laptop-id")
                clients["spare"] = acpClient("spare", "Spare").copy(online = false)
                probedOptions = { probe.await() }
            }
            val registry = object : PersistedSessionViewModelRegistry {
                override suspend fun open(rootAgentId: AgentId) = builtInResult.also { assertEquals(it.agentId, rootAgentId) }
                override suspend fun openAgent(agentId: AgentId): Nothing = error("Unexpected openAgent")
                override suspend fun releaseAgent(target: AgentTabViewModel) = error("Unexpected releaseAgent")
                override suspend fun release(rootAgentId: AgentId) = error("Unexpected release")
                override suspend fun archive(rootAgentId: AgentId) = error("Unexpected archive")
                override suspend fun unarchive(rootAgentId: AgentId) = error("Unexpected unarchive")
                override suspend fun delete(rootAgentId: AgentId): Nothing = error("Unexpected delete")
                override suspend fun shutdown() = Unit
            }
            val draft = object : NewSessionDraftPort {
                override val settings = agent.settings
                override val composer = agent.composer
                override val workspace = location
                override val environments = MutableStateFlow(listOf(
                    acpEnvironment("desktop-id", EnvironmentStatus.Online).copy(displayName = "Desktop"),
                    acpEnvironment("laptop-id", EnvironmentStatus.Online).copy(displayName = "Laptop"),
                    acpEnvironment("offline", EnvironmentStatus.Offline).copy(displayName = "Offline host"),
                ))
                override suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?) {
                    val pair = NewSessionWorkspace(target, assertNotNull(directory))
                    commits += pair
                    location.value = pair
                }
                override suspend fun <F> editDefaults(select: (KodexNewSessionSettings) -> F,
                    replace: (KodexNewSessionSettings) -> KodexNewSessionSettings) = error("Unexpected defaults edit")
                override fun updateWorkingDirectory(path: String) = error("Use the atomic workspace action")
                override suspend fun <T> submit(expectedRevision: Long, open: suspend (AgentId) -> T): T? {
                    val input = composer.state.value
                    if (input.revision != expectedRevision || input.text.isEmpty()) return null
                    nativePrompts += input.text
                    composer.clear(expectedRevision)
                    return open(builtInResult.agentId)
                }
                override fun close() = Unit
            }
            val model = DefaultNewSessionViewModelFactory({ _, _ -> draft }, ports.models, registry,
                { _, _ -> runtime }, owner, business).create(NewSessionViewModelArguments())
            model.composer.update("", 0)
            val settings = RootSettingsFixture(owner)
            val settingsRequests = mutableListOf<SettingsPage>()
            val app = object : NavigationApplication(emptyList()) {
                override val newSession = model
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override suspend fun openWorkingDirectoryPopup(target: AgentSettingsViewModel): ApplicationPopupState.WorkingDirectory {
                    assertSame(model, target)
                    val current = location.value
                    val picker = createTargetDirectoryViewModel(current.selectedTarget, current.directory, model.workspaceTargets,
                        { path, env -> newSessionWebPicker(owner, path, env) }, model::selectWorkspace)
                    return ApplicationPopupState.WorkingDirectory(picker).also { popup.value = it }
                }
                override suspend fun openSettingsPopup(target: PersistedSessionViewModel?, initialPage: SettingsPage): ApplicationPopupState.Settings {
                    assertNull(target)
                    settingsRequests += initialPage
                    return ApplicationPopupState.Settings(null, settings.root).also { popup.value = it }
                }
                override fun dismissPopup(expected: ApplicationPopupState.Open) = popup.compareAndSet(expected, ApplicationPopupState.Closed)
                override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
                    submittedRevisions += expectedRevision
                    val tab = when (val result = model.submit(expectedRevision)) {
                        is CreatedSession.BuiltIn -> ApplicationTab.BuiltInAgent(result.session)
                        is CreatedSession.Acp -> ApplicationTab.AcpSession(acpResult.also { assertEquals(it.sessionId, result.sessionId) })
                        null -> return null
                    }
                    val tabs = navigation.value.tabs + tab
                    navigation.value = navigation.value.copy(tabs = tabs, selection = ApplicationTabSelection.SelectedTab(tabs.lastIndex))
                    return tab
                }
            }
            val prefs = TestSidebarPreferences(SidebarSettings())
            val scene = OffscreenScene.create(width = 1100, height = 760) {
                WithUiRenderer(DraftRasterEditor) {
                    ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.ShiftEnter), prefs, { throw it }, { false })
                }
            }
            val localTrigger = "Working directory: Desktop: /project"
            val remoteTrigger = "Working directory: Laptop (Remote client): /laptop-id/home/review"
            fun hasBuiltInOptions() = scene.nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith("Runtime model: ") }
            }
            suspend fun openLocalChoices() {
                scene.clickDescription(localTrigger)
                scene.settle { scene.hasDescription("Target environment: Desktop") && scene.hasText("Select directory") }
                scene.clickDescription("Target environment: Desktop")
                scene.settle { scene.hasText("Laptop (Remote client)") && scene.hasText("Desktop (Spare) (offline)") }
            }
            try {
                scene.settle { scene.hasDescription(localTrigger) && scene.hasText("Start a new session") && hasBuiltInOptions() }
                assertTrue(scene.descriptionNode("Session settings").boundsInWindow.right <= scene.text("Send").boundsInWindow.left)
                scene.click("Send")
                assertTrue(submittedRevisions.isEmpty())
                val builtInRev = model.composer.update("First built-in task", 19)
                scene.settle { scene.hasText("Draft: First built-in task") }
                scene.click("Send")
                scene.settle { scene.hasText("Created locally") && !scene.hasText("Start a new session") }
                assertEquals(listOf("First built-in task"), nativePrompts)
                assertEquals(listOf(builtInRev), submittedRevisions)
                scene.clickDescription("New session")
                scene.settle { scene.hasText("Start a new session") }
                val input = "Two lines\nof draft"
                val acpRev = model.composer.update(input, input.length)
                scene.settle { scene.hasText("Draft: $input") }
                assertFalse(scene.hasText("New ACP"))
                assertFalse(scene.hasText("Laptop (Remote client)"))

                openLocalChoices()
                scene.click("Desktop (Spare) (offline)")
                assertTrue(scene.hasDescription("Target environment: Desktop"))
                scene.click("Desktop (Local client)")
                scene.settle { scene.hasDescription("Target environment: Desktop (Local client)") &&
                    scene.hasText("Desktop (Local client):/project") }
                assertTrue(commits.isEmpty())
                scene.click("Cancel")
                scene.settle { !scene.hasText("Select directory") && scene.hasDescription(localTrigger) }

                openLocalChoices()
                scene.click("Manage ACP clients in Settings…")
                scene.settle { settingsRequests == listOf(SettingsPage.Acp) && !scene.hasText("Select directory") }
                app.dismissPopup(assertIs<ApplicationPopupState.Settings>(app.popup.value))
                scene.settle { scene.hasText("Draft: $input") && scene.semanticsOwnerCount() == 1 }
                openLocalChoices()
                scene.click("Laptop (Remote client)")
                scene.settle { scene.hasText("review/") && scene.hasText("Laptop (Remote client):/laptop-id/home") }
                assertTrue(commits.isEmpty())
                scene.key(Key.R)
                scene.settle { scene.hasText("Filter: r") }
                scene.key(Key.Enter)
                scene.settle { scene.hasText("Laptop (Remote client):/laptop-id/home/review") && scene.hasText("Filter: type letters") }
                assertTrue(commits.isEmpty())
                scene.click("Select")
                scene.settle { scene.hasDescription(remoteTrigger) && scene.hasText("Loading client options…") }
                assertEquals(listOf(NewSessionWorkspace(remote, "/laptop-id/home/review")), commits)
                assertTrue(scene.hasText("Draft: $input"))
                assertFalse(hasBuiltInOptions())
                assertEquals("Online", scene.descriptionNode(remoteTrigger).config.getOrNull(SemanticsProperties.StateDescription))
                probe.complete(acpOptions)
                scene.settle { scene.hasDescription("Model: Fast") && scene.hasDescription("Style: Brief") }
                scene.clickDescription("Style: Brief")
                scene.settle { scene.hasDescription("Style: Full") }
                scene.clickDescription("Style: Full")
                scene.settle { model.acpConfiguration.value?.configOverrides == mapOf("style" to "full") }
                scene.click("Send")
                scene.settle { scene.hasText("ACP: Example") && !scene.hasText("Start a new session") }
                assertEquals(AcpWebBusiness.Spawn("remote", "/laptop-id/home/review", mapOf("style" to "full"),
                    listOf(AcpPromptPart.Text(input))), business.spawn)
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

private object DraftRasterEditor : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?, onSubmit: (String, Int) -> Unit,
        label: String, enabled: Boolean, readOnly: Boolean, autoFocus: Boolean, multiline: Boolean,
        maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) {
        assertTrue(multiline)
        assertEquals(6, maximumLines)
        androidx.compose.material3.Text("Draft: $text")
    }
}
