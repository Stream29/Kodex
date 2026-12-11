package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.SelectProviderToSend
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val workspaceRefreshIsolationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("draft honors the configured ACP environment and creates through G45 before submitting") {
        val defaults = KodexNewSessionSettings(
            defaultEnvironmentId = "remote",
            providerConfig = AgentProviderConfig.Acp("remote-acp", mapOf("mode" to "review")),
        )
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"), defaults)
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val draft = app.viewModel.newSession
            val clientConfigId = "remote-acp"
            withTimeout(5.seconds) {
                draft.runtimeConfiguration.state.first { (it.runner as? RuntimeRunnerConfiguration.Acp)?.online == true }
            }
            assertEquals("remote", draft.environmentId.value)
            assertEquals(DraftProviderSelection.Selected(AgentProviderConfig.Acp("remote-acp", mapOf("mode" to "review"))),
                draft.settings.value.providerSelection)
            draft.updateWorkingDirectory("/remote/project")
            withTimeout(5.seconds) { draft.settings.first { it.cwd?.path == "/remote/project" } }
            draft.runtimeConfiguration.select(RuntimeMenuSelection.AcpConfiguration(clientConfigId, mapOf("mode" to "code")))
            assertNotNull(app.viewModel.submitNewSession(draft.composer.update("first ACP message")))
            assertEquals(
                SessionSpawnRequest(AgentCwd("remote", "/remote/project"), AgentProviderConfig.Acp("remote-acp", mapOf("mode" to "code"))),
                http.spawnRequest,
            )
            assertEquals(1, http.count("G45"))
            assertEquals(listOf(ContentItem.InputText("first ACP message")), http.submittedContent)
        }
    }

    test("draft drops incompatible ACP without creating, then retains an explicit Responses choice across moves") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"), KodexNewSessionSettings(
            defaultEnvironmentId = "remote", providerConfig = AgentProviderConfig.Acp("remote-acp"),
        ))
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val draft = app.viewModel.newSession
            val revision = draft.composer.update("keep this prompt")
            draft.updateEnvironmentAndDirectory("local", "/local/project")
            withTimeout(5.seconds) {
                draft.settings.first { it.cwd == AgentCwd("local", "/local/project") && it.providerSelection == DraftProviderSelection.Unselected }
                draft.submissionBlock.first { it == SelectProviderToSend }
            }
            assertNull(draft.submit(revision))
            assertEquals(0, http.count("G45"))
            assertEquals("keep this prompt", draft.composer.state.value.text)
            val provider = AgentProviderConfig.Responses("test-provider", OpenAiModelId("gpt-6.2-sol"))
            draft.updateModelConfiguration(provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier)
            draft.updateEnvironmentAndDirectory("remote", "/remote/project")
            withTimeout(5.seconds) {
                draft.settings.first { it.cwd == AgentCwd("remote", "/remote/project") && it.providerConfig == provider.toSelection() }
            }
            assertNotNull(draft.submit(revision))
            assertEquals(SessionSpawnRequest(AgentCwd("remote", "/remote/project"), provider.toSelection()), http.spawnRequest)
        }
    }

    test("active ACP stages without writes, retains on rejection, and atomically applies a valid provider") {
        val original = AgentCwd("local", "/workspace")
        val acp = AgentProviderConfig.Acp("local-acp")
        val http = WorkspaceFaultHttpClient(original, initialRunner = AgentRunnerSettings.fresh(acp))
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val tab = app.viewModel.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            val initial = assertNotNull(agent.workspace.value)
            val staged = AgentCwd("remote", "/staged")
            assertEquals(staged, agent.updateWorkspace(initial.environmentId, initial.path, staged.environmentId, staged.path))
            assertEquals(staged, agent.pendingWorkspace.value)
            assertEquals(initial, agent.workspace.value)
            assertEquals(acp, agent.settings.value.runner.providerConfig)
            assertEquals(0, http.count(S.switchLlm.id))
            withTimeout(5.seconds) {
                agent.runtimeConfiguration.state.first { it.runner == RuntimeRunnerConfiguration.Unselected("remote") }
                agent.composer.state.first { !it.submitEnabled }
            }
            val message = listOf(ContentItem.InputText("keep"))
            assertEquals(SelectProviderToSend, assertFailsWith<IllegalStateException> { agent.submit(message) }.message)
            assertNull(http.submittedContent)

            val selection = RuntimeMenuSelection.ResponsesModel(
                "test-provider", OpenAiModelId("new-model"), ReasoningEffort.High, ServiceTier.Fast,
            )
            http.executionHandler = { ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy) }
            assertIs<RuntimeConfigurationResult.Rejected>(agent.runtimeConfiguration.select(selection))
            assertEquals(staged, agent.pendingWorkspace.value)
            http.executionHandler = { request ->
                assertEquals(staged, request.targetCwd)
                val provider = assertIs<AgentProviderConfig.Responses>(request.targetProviderConfig)
                assertEquals(selection.model, provider.model)
                ReconfigureAgentExecutionResult.Updated(http.latestIndexFlow.value, staged, AgentRunnerSettings.fresh(provider))
            }
            assertEquals(RuntimeConfigurationResult.Applied, agent.runtimeConfiguration.select(selection))
            assertEquals(2, http.count(S.switchLlm.id))
            assertEquals(staged, agent.workspace.value)
            assertNull(agent.pendingWorkspace.value)
            withTimeout(5.seconds) { agent.composer.state.first { it.submitEnabled } }
        }
    }

    test("active ACP patches option sets and removals and drops staging on an external workspace change") {
        val initial = AgentCwd("local", "/workspace")
        val provider = AgentProviderConfig.Acp("local-acp", mapOf("mode" to "review"))
        val http = WorkspaceFaultHttpClient(
            initial, KodexNewSessionSettings(defaultEnvironmentId = "local", providerConfig = provider),
            initialRunner = AgentRunnerSettings.fresh(provider),
        )
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val agent = assertIs<RpcAgentViewModel>(app.viewModel.openAgent(WorkspaceTestChildId).agent.value)
            val runtime = agent.runtimeConfiguration
            withTimeout(5.seconds) { runtime.state.first { (it.runner as? RuntimeRunnerConfiguration.Acp)?.online == true } }
            assertEquals(RuntimeConfigurationResult.Applied,
                runtime.select(RuntimeMenuSelection.AcpConfiguration("local-acp", mapOf("mode" to "code"))))
            assertEquals(1, http.count(S.switchLlm.id))
            assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("mode", "code"), http.lastExecutionControl?.intent)
            val multiple = mapOf("model" to "fast", "level" to "high")
            assertEquals(RuntimeConfigurationResult.Applied,
                runtime.select(RuntimeMenuSelection.AcpConfiguration("local-acp", multiple)))
            assertEquals(2, http.count(S.switchLlm.id))
            assertEquals(
                ExecutionConfigurationIntent.Patch.AcpOptions(multiple + ("mode" to null)),
                http.lastExecutionControl?.intent,
            )

            val staged = AgentCwd("remote", "/staged")
            agent.updateWorkspace(initial.environmentId, initial.path, staged.environmentId, staged.path)
            assertEquals(staged, agent.pendingWorkspace.value)
            assertFailsWith<IllegalStateException> {
                runtime.select(RuntimeMenuSelection.AcpConfiguration("local-acp", multiple))
            }
            assertEquals(staged, agent.pendingWorkspace.value)
            assertEquals(2, http.count(S.switchLlm.id))
            val external = initial.copy(path = "/external")
            http.commitWorkspace(external, AgentRunnerSettings.fresh(provider))
            withTimeout(5.seconds) {
                agent.workspace.first { it == external }
                agent.pendingWorkspace.first { it == null }
                agent.composer.state.first { it.submitEnabled }
            }
            agent.updateWorkspace(external.environmentId, external.path, staged.environmentId, staged.path)
            assertEquals(staged, agent.pendingWorkspace.value)
            agent.close()
            assertNull(agent.pendingWorkspace.value)
        }
    }

    test("a child refreshes its workspace and settings from its own index without root catalog changes") {
        val initial = AgentCwd("local", "/workspace")
        val updated = AgentCwd("remote", "/workspace")
        val http = WorkspaceFaultHttpClient(initial)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = initial.path) { app ->
            val tab = app.viewModel.openAgent(WorkspaceTestChildId)
            val agent = assertIs<RpcAgentViewModel>(tab.agent.value)
            val settingsSource = RpcSessionSettingsSource(agent, this, { tab.agent.value === agent }, canRenameSession = false)
            try {
                assertEquals(initial, agent.workspace.value)
                assertEquals("local", tab.environmentId.value)
                val previousRevision = assertIs<SessionSettingsDataState.Available>(settingsSource.state.value).snapshot.revision
                val model = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("child-after-move"))
                http.commitWorkspace(updated, AgentRunnerSettings.fresh(model))
                withTimeout(5.seconds) {
                    agent.workspace.first { it == updated }
                    tab.environmentId.first { it == "remote" }
                    agent.environment.first { it?.environmentId?.value == "remote" }
                    val snapshot = settingsSource.state.first {
                        it is SessionSettingsDataState.Available && it.snapshot.settings.cwd == updated
                    } as SessionSettingsDataState.Available
                    assertEquals(model, snapshot.snapshot.settings.runner.providerConfig)
                    assertTrue(snapshot.snapshot.revision > previousRevision)
                }
                assertEquals(0, http.g39Opens)
                val root = app.viewModel.openSession(WorkspaceTestSessionId)
                assertEquals(initial, root.settings.value.cwd)
                val group = http.unary(G.listSessionGroupHeads, Unit, Unit) { true }.single()
                assertEquals(initial.environmentId, group.environmentId)
                assertEquals(initial.path, group.cwd)
            } finally {
                settingsSource.close()
            }
        }
    }
    test("A61 model reconfiguration distinguishes rejection, unconfirmed receipt, cancellation and success") {
        val originalWorkspace = AgentCwd("local", "/workspace")
        val http = WorkspaceFaultHttpClient(originalWorkspace)
        http.enqueueG39Stream(initialNonce = 1L)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = originalWorkspace.path) { app ->
            val tab = app.viewModel.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            val vm = agent.runtimeConfiguration
            val selection = RuntimeMenuSelection.ResponsesModel(
                null, OpenAiModelId("reconfigured"), ReasoningEffort.High, ServiceTier.Fast,
            )
            val originalRunner = agent.settings.value.runner
            val busy = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Server busy")
            http.executionHandler = { busy }
            val rejection = assertIs<RuntimeConfigurationResult.Rejected>(vm.select(selection))
            assertEquals(busy, rejection.rejection)
            assertEquals(originalRunner, agent.settings.value.runner)
            assertEquals(originalWorkspace, agent.workspace.value)
            assertEquals(1, http.count(S.switchLlm.id))

            http.executionHandler = { throw BusinessCallException(BusinessCallFailure.Unconfirmed) }
            val refreshed = AgentCwd("local", "/confirmed-by-read")
            http.backendWorkspace = refreshed
            val unknown = assertFailsWith<IllegalStateException> { vm.select(selection) }
            assertTrue(unknown.message.orEmpty().contains("Could not confirm"))
            assertEquals(refreshed, agent.workspace.value)
            assertEquals(2, http.count(S.switchLlm.id))

            val cancellation = CancellationException("Configuration caller cancelled")
            http.executionHandler = { throw cancellation }
            val observed = assertFailsWith<CancellationException> { vm.select(selection) }
            assertSame(cancellation, generateSequence(observed as Throwable) { it.cause }.last())
            assertEquals(3, http.count(S.switchLlm.id))

            http.executionHandler = { request ->
                assertEquals(refreshed, request.targetCwd)
                val runner = assertIs<AgentProviderConfig.Responses>(request.targetProviderConfig)
                assertEquals(selection.model, runner.model)
                assertEquals(selection.tier, runner.serviceTier)
                ReconfigureAgentExecutionResult.Updated(http.latestIndexFlow.value, refreshed, AgentRunnerSettings.fresh(runner))
            }
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(selection))
            assertEquals(4, http.count(S.switchLlm.id))
        }
    }

    test("workspace picker retains its original A61 target across failed, cancelled and successful attempts") {
        val original = AgentCwd("local", "/workspace")
        val http = WorkspaceFaultHttpClient(original)
        http.enqueueG39Stream(initialNonce = 1L)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = original.path) { app ->
            val root = app.viewModel
            val tab = root.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            val target = AgentPageActionTarget(tab, agent) { root.navigation.value.selectedTab === tab }
            val popup = assertNotNull(root.openAgentWorkingDirectoryPopup(target))
            val picker = assertIs<WorkspaceDirectoryViewModel>(popup.viewModel)

            val busyMessage = "Cannot reconfigure execution while a turn is running."
            http.executionHandler = { ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, busyMessage) }
            assertEquals(false, picker.select(picker.picker, "/busy"))
            assertEquals(busyMessage, picker.draft.value.error)
            assertEquals(original, agent.workspace.value)
            assertSame(popup, root.popup.value)

            val unexpected = IllegalStateException("Workspace transport failure")
            http.executionHandler = { throw unexpected }
            assertEquals(false, picker.select(picker.picker, "/failure"))
            assertEquals(unexpected.message, picker.draft.value.error)

            val cancellation = CancellationException("Workspace submission cancelled")
            http.executionHandler = { throw cancellation }
            val observed = assertFailsWith<CancellationException> { picker.select(picker.picker, "/cancelled") }
            assertSame(cancellation, generateSequence(observed as Throwable) { it.cause }.last())
            assertEquals(false, picker.draft.value.submitting)
            assertSame(popup, root.popup.value)

            http.executionHandler = null
            assertTrue(picker.select(picker.picker, "/confirmed"))
            assertEquals(AgentCwd("local", "/confirmed"), agent.workspace.value)
            assertEquals(ExecutionConfigurationIntent.Patch.Workspace(AgentCwd("local", "/confirmed")), http.lastExecutionControl?.intent)
            assertEquals(4, http.count(S.switchLlm.id))
        }
    }

    test("a directory patch observes the daemon-canonical path without replacing the runner") {
        val original = AgentCwd("local", "/workspace")
        val canonical = original.copy(path = "/canonical/project")
        val http = WorkspaceFaultHttpClient(original)
        http.executionHandler = { request ->
            assertEquals(original.copy(path = "../project"), request.targetCwd)
            ReconfigureAgentExecutionResult.Updated(4, canonical, AgentRunnerSettings.fresh(request.targetProviderConfig))
        }
        http.directoryValidation = { query ->
            assertEquals(DirectoryQuery("../project", original.path, original.environmentId), query)
            DirectoryValidationResult.Directory(canonical.path)
        }
        withFrontendApplication(httpFrontendServices(http), workingDirectory = original.path) { app ->
            val tab = app.viewModel.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            val runner = agent.settings.value.runner
            withTimeout(5.seconds) { agent.updateWorkingDirectory("../project") }
            assertEquals(canonical, agent.workspace.value)
            assertEquals(runner, agent.settings.value.runner)
            assertEquals(ExecutionConfigurationIntent.Patch.WorkingDirectory("../project"), http.lastExecutionControl?.intent)
            assertEquals(1, http.count(S.switchLlm.id))
        }
    }

    test("A35 retry exhaustion isolates workspace sync, preserves tab/history/draft/subscriptions, blocks writes, and recovers on change or manual retry") {
        val http = WorkspaceFaultHttpClient(
            initialWorkspace = AgentCwd("local", "/workspace-1"),
        )
        val firstG39 = http.enqueueG39Stream(initialNonce = 1L)

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace-1") { app ->
            val root = app.viewModel
            val tab = root.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            withTimeout(5.seconds) { firstG39.subscribed.await() }

            // Wait for real history items to materialize so we can prove history remains intact.
            val initialHistory = withTimeout(5.seconds) {
                agent.history.historyItems.first { it.size >= 2 }
            }
            val initialFirstItem = initialHistory.peek(0)
            val initialDraft = "unsent draft text"
            agent.composer.update(initialDraft)

            assertEquals(AgentCwd("local", "/workspace-1"), agent.workspace.value)
            assertEquals(AgentWorkspaceSyncState.Synced, agent.workspaceSyncState.value)
            assertEquals(1, http.count("A35"))
            assertEquals(1, http.g39Opens)

            // Inject A35 failure simulating normal HTTP read retry exhaustion (2 attempts: initial + 1 retry).
            val exhaustedError = reportedError(
                code = BusinessErrorCode.UNAVAILABLE,
                requestId = "req-a35-exhausted",
                effect = BusinessEffect.Unknown,
            )
            http.backendWorkspace = AgentCwd("remote", "/workspace-2")
            http.a35Handler = {
                http.recordA35RetryExhaustionAttempt()
                throw exhaustedError
            }

            // Trigger a background workspace refresh via G39 change notification.
            firstG39.emit(2L)

            val unsynced = withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
            }
            assertIs<AgentWorkspaceSyncState.Unsynced>(unsynced)
            assertEquals("UNAVAILABLE", unsynced.errorCode)
            assertEquals("req-a35-exhausted", unsynced.requestId)
            assertTrue("req-a35-exhausted" in unsynced.detail)

            // Confirm no busy background retry loop after normal retries exhaust.
            val a35CountAfterExhaustion = http.count("A35")
            delay(80)
            assertEquals(a35CountAfterExhaustion, http.count("A35"))
            assertEquals(1, http.g39Opens)

            // Same open tab, same AgentViewModel, intact history, intact draft, last confirmed workspace preserved.
            assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
            assertEquals(AgentLifecycleState.Open, agent.lifecycle.value)
            assertSame(agent, tab.rootAgent.value)
            assertEquals(initialHistory.size, agent.history.historyItems.value.size)
            assertSame(initialFirstItem, agent.history.historyItems.value.peek(0))
            assertEquals(initialDraft, agent.composer.state.value.text)
            assertEquals(AgentCwd("local", "/workspace-1"), agent.workspace.value)
            assertEquals("local", agent.environmentId.value)
            assertEquals("local", tab.environmentId.value)

            // Healthy subscriptions remain live while workspace is Unsynced.
            http.turnStateFlow.value = TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1L), TurnPhase.Compacting)
            withTimeout(5.seconds) { agent.turnState.first { it is TurnState.Active } }
            http.turnStateFlow.value = TurnState.NotActive
            withTimeout(5.seconds) { agent.turnState.first { it == TurnState.NotActive } }
            withTimeout(5.seconds) { agent.state.first { it == AgentStateSnapshot.AssistantFinal } }

            // Unsynced state blocks workspace edits without emitting any writes.
            val pageTarget = AgentPageActionTarget(tab, agent) { root.navigation.value.selectedTab === tab }
            assertFailsWith<IllegalStateException> {
                agent.updateWorkspace("local", "/workspace-1", "local", "/workspace-edited")
            }
            assertFailsWith<IllegalStateException> {
                agent.updateWorkingDirectory("/workspace-edited")
            }
            assertFailsWith<IllegalStateException> {
                root.openAgentWorkingDirectoryPopup(pageTarget)
            }
            assertFailsWith<IllegalStateException> {
                root.openWorkingDirectoryPopup(agent)
            }
            assertEquals(ApplicationPopupState.Closed, root.popup.value)
            assertEquals(0, http.count(S.switchLlm.id))
            assertEquals(0, http.count("A11"))

            // Recovery Path 1: Subsequent normal G39 change notification syncs the new workspace and returns to Synced.
            http.a35Handler = null
            firstG39.emit(3L)
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            assertEquals(AgentCwd("remote", "/workspace-2"), agent.workspace.value)
            assertEquals("remote", agent.environmentId.value)
            assertEquals("remote", tab.environmentId.value)
            assertSame(agent, tab.rootAgent.value)
            assertEquals(initialDraft, agent.composer.state.value.text)
            assertEquals(initialHistory.size, agent.history.historyItems.value.size)
            assertEquals(0, http.count(S.switchLlm.id))

            // Recovery Path 2: Fail A35 with Unconfirmed, verify no background retry loop, then recover via retryWorkspaceSync().
            http.backendWorkspace = AgentCwd("local", "/workspace-3")
            http.a35Handler = { throw BusinessCallException(BusinessCallFailure.Unconfirmed) }
            firstG39.emit(4L)
            val unconfirmedState = withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
            }
            assertIs<AgentWorkspaceSyncState.Unsynced>(unconfirmedState)
            assertEquals("UNCONFIRMED", unconfirmedState.errorCode)
            assertNull(unconfirmedState.requestId)
            val countAfterUnconfirmed = http.count("A35")
            delay(80)
            assertEquals(countAfterUnconfirmed, http.count("A35"))

            // Gate A35 during manual retry so we can observe Refreshing state deterministically.
            val manualGate = SimpleGate()
            http.a35Handler = {
                manualGate.entered.complete(Unit)
                manualGate.release.await()
                http.backendWorkspace
            }
            agent.retryWorkspaceSync()
            withTimeout(5.seconds) { manualGate.entered.await() }
            assertEquals(AgentWorkspaceSyncState.Refreshing, agent.workspaceSyncState.value)

            manualGate.release.complete(Unit)
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            assertEquals(AgentCwd("local", "/workspace-3"), agent.workspace.value)
            assertEquals("local", agent.environmentId.value)
            assertSame(agent, tab.rootAgent.value)
            assertEquals(initialDraft, agent.composer.state.value.text)
            // Healthy G39 was not needlessly reopened, and no writes were emitted.
            assertEquals(1, http.g39Opens)
            assertEquals(0, http.count(S.switchLlm.id))
        }
    }

    test("G39 stream exhaustion and 429 BUSY stay isolated, keep latestIndex A35 working, coalesce manual retry with same-nonce first frame, and require both G39 and A35 to recover") {
        val http = WorkspaceFaultHttpClient(
            initialWorkspace = AgentCwd("local", "/w1"),
        )
        val stream1 = http.enqueueG39Stream(initialNonce = 10L)

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
            val root = app.viewModel
            val tab = root.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            withTimeout(5.seconds) { stream1.subscribed.await() }
            agent.composer.update("keep-me-g39")

            // 1. Fail G39 stream as if SSE reconnect budget exhausted (throws BusinessCallFailure.Unconfirmed).
            stream1.fail(BusinessCallException(BusinessCallFailure.Unconfirmed))
            val exhaustedUnsynced = withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
            }
            assertIs<AgentWorkspaceSyncState.Unsynced>(exhaustedUnsynced)
            assertEquals("UNCONFIRMED", exhaustedUnsynced.errorCode)
            assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
            assertSame(agent, tab.rootAgent.value)
            assertEquals("keep-me-g39", agent.composer.state.value.text)

            // Confirm no busy G39 retry loop after exhaustion.
            delay(80)
            assertEquals(1, http.g39Opens)
            assertEquals(0, http.activeG39Streams)

            // 2. While G39 is stopped, latestIndex changes STILL trigger A35 workspace refresh!
            http.backendWorkspace = AgentCwd("local", "/w2-via-latest-index")
            val a35BeforeLatestIndex = http.count("A35")
            http.latestIndexFlow.value = 3
            withTimeout(5.seconds) {
                agent.workspace.first { it == AgentCwd("local", "/w2-via-latest-index") }
            }
            assertEquals(a35BeforeLatestIndex + 1, http.count("A35"))
            // G39 is still stopped, so workspaceSyncState MUST remain Unsynced!
            assertIs<AgentWorkspaceSyncState.Unsynced>(agent.workspaceSyncState.value)

            // 3. Partial recovery #1: retryWorkspaceSync() -> A35 succeeds, but G39 reopen fails with 429 BUSY.
            // Unsynced must NOT clear because G39 failed; no busy retry loop.
            val busyError = reportedError(
                code = BusinessErrorCode.BUSY,
                requestId = "req-g39-busy-1",
                effect = BusinessEffect.NotApplied,
            )
            http.enqueueG39Failure(busyError)
            http.backendWorkspace = AgentCwd("local", "/w2-busy")
            agent.retryWorkspaceSync()
            val busyUnsynced = withTimeout(5.seconds) {
                agent.workspaceSyncState.first {
                    it is AgentWorkspaceSyncState.Unsynced && it.errorCode == "BUSY"
                }
            }
            assertIs<AgentWorkspaceSyncState.Unsynced>(busyUnsynced)
            assertEquals("req-g39-busy-1", busyUnsynced.requestId)
            assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
            assertSame(agent, tab.rootAgent.value)
            assertEquals(AgentCwd("local", "/w2-busy"), agent.workspace.value)
            delay(80)
            assertEquals(2, http.g39Opens)
            assertEquals(0, http.activeG39Streams)

            // 4. Partial recovery #2: retryWorkspaceSync() -> G39 reopens with SAME nonce (10L), while A35 fails.
            // Unsynced must NOT clear because A35 failed even though G39 recovered!
            val stream3 = http.enqueueG39Stream(initialNonce = 10L)
            val partialA35Error = reportedError(
                code = BusinessErrorCode.UNAVAILABLE,
                requestId = "req-a35-partial",
                effect = BusinessEffect.Unknown,
            )
            http.a35Handler = { throw partialA35Error }
            agent.retryWorkspaceSync()
            val partialUnsynced = withTimeout(5.seconds) {
                agent.workspaceSyncState.first {
                    it is AgentWorkspaceSyncState.Unsynced && it.errorCode == "UNAVAILABLE"
                }
            }
            assertIs<AgentWorkspaceSyncState.Unsynced>(partialUnsynced)
            assertEquals("req-a35-partial", partialUnsynced.requestId)
            withTimeout(5.seconds) { stream3.subscribed.await() }
            assertEquals(1, http.activeG39Streams)

            // Now clear A35 failure and retry: G39 is already healthy (not reopened), A35 succeeds -> Synced!
            http.a35Handler = null
            http.backendWorkspace = AgentCwd("local", "/w3-recovered")
            val g39OpensBeforeA35Only = http.g39Opens
            agent.retryWorkspaceSync()
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            assertEquals(g39OpensBeforeA35Only, http.g39Opens)
            assertEquals(AgentCwd("local", "/w3-recovered"), agent.workspace.value)

            // 5. Coalescing test (Ordering A: G39 emits SAME nonce 10L BEFORE A35 finishes) + repeated clicks while in flight.
            stream3.fail(
                reportedError(
                    code = BusinessErrorCode.BUSY,
                    requestId = "req-g39-busy-2",
                    effect = BusinessEffect.NotApplied,
                ),
            )
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced && it.errorCode == "BUSY" }
            }
            val g39GateA = SimpleGate()
            val a35GateA = SimpleGate()
            val stream4 = http.enqueueG39Stream(initialNonce = 10L, beforeFirstFrame = g39GateA)
            http.backendWorkspace = AgentCwd("remote", "/w4-coalesced-a")
            http.a35Handler = {
                a35GateA.entered.complete(Unit)
                a35GateA.release.await()
                http.backendWorkspace
            }

            val g39BeforeA = http.g39Opens
            val a35BeforeA = http.count("A35")
            // Click retryWorkspaceSync() 3 times rapidly while in flight -> must coalesce into ONE recovery!
            agent.retryWorkspaceSync()
            agent.retryWorkspaceSync()
            agent.retryWorkspaceSync()

            withTimeout(5.seconds) { g39GateA.entered.await() }
            withTimeout(5.seconds) { a35GateA.entered.await() }
            assertEquals(AgentWorkspaceSyncState.Refreshing, agent.workspaceSyncState.value)

            // Release G39 first (same nonce 10L!) while A35 is still in flight: stays Refreshing, NO duplicate A35.
            g39GateA.release.complete(Unit)
            delay(50)
            assertEquals(AgentWorkspaceSyncState.Refreshing, agent.workspaceSyncState.value)
            assertEquals(a35BeforeA + 1, http.count("A35"))

            // Release A35 -> both recovered -> Synced, with EXACTLY 1 G39 reopen and 1 A35 call!
            a35GateA.release.complete(Unit)
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            delay(50)
            assertEquals(AgentCwd("remote", "/w4-coalesced-a"), agent.workspace.value)
            assertEquals(g39BeforeA + 1, http.g39Opens)
            assertEquals(a35BeforeA + 1, http.count("A35"))
            assertEquals(0, http.count(S.switchLlm.id))

            // 6. Coalescing test (Ordering B: A35 finishes BEFORE G39 emits SAME nonce 10L).
            stream4.fail(
                reportedError(
                    code = BusinessErrorCode.BUSY,
                    requestId = "req-g39-busy-3",
                    effect = BusinessEffect.NotApplied,
                ),
            )
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced && it.errorCode == "BUSY" }
            }
            val g39GateB = SimpleGate()
            val a35GateB = SimpleGate()
            http.enqueueG39Stream(initialNonce = 10L, beforeFirstFrame = g39GateB)
            http.backendWorkspace = AgentCwd("local", "/w5-coalesced-b")
            http.a35Handler = {
                a35GateB.entered.complete(Unit)
                a35GateB.release.await()
                http.backendWorkspace
            }

            val g39BeforeB = http.g39Opens
            val a35BeforeB = http.count("A35")
            agent.retryWorkspaceSync()
            agent.retryWorkspaceSync()
            withTimeout(5.seconds) { g39GateB.entered.await() }
            withTimeout(5.seconds) { a35GateB.entered.await() }

            // Release A35 first while G39 is still reopening: must stay Refreshing until G39 emits its first frame!
            a35GateB.release.complete(Unit)
            delay(50)
            assertEquals(AgentWorkspaceSyncState.Refreshing, agent.workspaceSyncState.value)

            // Release G39 (same nonce 10L) -> Synced with NO duplicate A35!
            g39GateB.release.complete(Unit)
            withTimeout(5.seconds) {
                agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            delay(50)
            assertEquals(AgentCwd("local", "/w5-coalesced-b"), agent.workspace.value)
            assertEquals(g39BeforeB + 1, http.g39Opens)
            assertEquals(a35BeforeB + 1, http.count("A35"))
            assertEquals(0, http.count(S.switchLlm.id))
            assertSame(agent, tab.rootAgent.value)
            assertEquals("keep-me-g39", agent.composer.state.value.text)
        }
    }

    test("terminal A35 errors follow session missing/failed path while single G39 FORBIDDEN or BUSY rejection does NOT terminate the session") {
        // Case 1: Single G39 FORBIDDEN rejection keeps tab Open, same Agent, isolated as Unsynced.
        run {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
            http.enqueueG39Failure(
                reportedError(
                    code = BusinessErrorCode.FORBIDDEN,
                    requestId = "req-g39-forbidden",
                    effect = BusinessEffect.NotApplied,
                ),
            )
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
                val tab = app.viewModel.openSession(WorkspaceTestSessionId)
                val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
                val unsynced = withTimeout(5.seconds) {
                    agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
                }
                assertIs<AgentWorkspaceSyncState.Unsynced>(unsynced)
                assertEquals("FORBIDDEN", unsynced.errorCode)
                assertEquals("req-g39-forbidden", unsynced.requestId)
                delay(80)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertEquals(1, http.g39Opens)
            }
        }

        // Case 2: Single G39 BUSY rejection keeps tab Open, same Agent, isolated as Unsynced.
        run {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
            http.enqueueG39Failure(
                reportedError(
                    code = BusinessErrorCode.BUSY,
                    requestId = "req-g39-busy",
                    effect = BusinessEffect.NotApplied,
                ),
            )
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
                val tab = app.viewModel.openSession(WorkspaceTestSessionId)
                val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
                val unsynced = withTimeout(5.seconds) {
                    agent.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
                }
                assertIs<AgentWorkspaceSyncState.Unsynced>(unsynced)
                assertEquals("BUSY", unsynced.errorCode)
                assertEquals("req-g39-busy", unsynced.requestId)
                delay(80)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertEquals(1, http.g39Opens)
            }
        }

        // Case 3: Terminal A35 SESSION_NOT_FOUND transitions open tab to Missing/Failed and closes streams.
        run {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
            val stream = http.enqueueG39Stream(initialNonce = 1L)
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
                val tab = app.viewModel.openSession(WorkspaceTestSessionId)
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                withTimeout(5.seconds) { stream.subscribed.await() }

                http.a35Handler = {
                    throw reportedError(
                        code = BusinessErrorCode.SESSION_NOT_FOUND,
                        requestId = "req-a35-session-missing",
                        effect = BusinessEffect.NotApplied,
                    )
                }
                stream.emit(2L)
                val failed = withTimeout(5.seconds) {
                    tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                }
                assertIs<PersistedSessionLifecycleState.Failed>(failed)
                assertEquals("Session no longer exists.", failed.detail)
                assertNull(tab.rootAgent.value)
                withTimeout(5.seconds) {
                    while (http.activeG39Streams > 0 || http.activeAgentStreams > 0) delay(10)
                }
            }
        }

        // Case 4: Terminal A35 AGENT_NOT_FOUND transitions open root tab to Missing/Failed and closes streams.
        run {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
            val stream = http.enqueueG39Stream(initialNonce = 1L)
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
                val tab = app.viewModel.openSession(WorkspaceTestSessionId)
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                withTimeout(5.seconds) { stream.subscribed.await() }

                http.a35Handler = {
                    throw reportedError(
                        code = BusinessErrorCode.AGENT_NOT_FOUND,
                        requestId = "req-a35-agent-missing",
                        effect = BusinessEffect.NotApplied,
                    )
                }
                stream.emit(2L)
                val failed = withTimeout(5.seconds) {
                    tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                }
                assertIs<PersistedSessionLifecycleState.Failed>(failed)
                assertEquals("Session no longer exists.", failed.detail)
                assertNull(tab.rootAgent.value)
                withTimeout(5.seconds) {
                    while (http.activeG39Streams > 0 || http.activeAgentStreams > 0) delay(10)
                }
            }
        }

        // Case 5: Terminal A35 UNAUTHENTICATED transitions open tab to Failed and closes streams.
        run {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
            val stream = http.enqueueG39Stream(initialNonce = 1L)
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
                val tab = app.viewModel.openSession(WorkspaceTestSessionId)
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                withTimeout(5.seconds) { stream.subscribed.await() }

                http.a35Handler = {
                    throw reportedError(
                        code = BusinessErrorCode.UNAUTHENTICATED,
                        requestId = "req-a35-unauth",
                        effect = BusinessEffect.NotApplied,
                    )
                }
                stream.emit(2L)
                val failed = withTimeout(5.seconds) {
                    tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                }
                assertIs<PersistedSessionLifecycleState.Failed>(failed)
                assertTrue("HTTP 401 UNAUTHENTICATED" in failed.detail)
                assertTrue("requestId=req-a35-unauth" in failed.detail)
                val authenticationFailure = assertNotNull(app.authenticationExpired.value)
                assertEquals("Agent view failed. $authenticationFailure", failed.detail)
                assertNull(tab.rootAgent.value)
                withTimeout(5.seconds) {
                    while (http.activeG39Streams > 0 || http.activeAgentStreams > 0) delay(10)
                }
            }
        }
    }

    test("stale A35 responses never overwrite confirmed A61 updates or newer bindings, and sync retry never replays a write") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/w1"))
        val stream1 = http.enqueueG39Stream(initialNonce = 1L)

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/w1") { app ->
            val root = app.viewModel
            val tab1 = root.openSession(WorkspaceTestSessionId)
            val agent1 = withTimeout(5.seconds) { tab1.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab1.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            withTimeout(5.seconds) { stream1.subscribed.await() }

            // 1. A late A35 response cannot overwrite a confirmed workspace update.
            val staleSuccessGate = SimpleGate()
            var staleSuccessDelivered = false
            http.a35Handler = {
                if (!staleSuccessDelivered) {
                    staleSuccessDelivered = true
                    staleSuccessGate.entered.complete(Unit)
                    staleSuccessGate.release.await()
                    AgentCwd("local", "/w1-stale-late-response")
                } else {
                    http.backendWorkspace
                }
            }
            stream1.emit(2L)
            withTimeout(5.seconds) { staleSuccessGate.entered.await() }

            // While stale A35 is in flight, perform a confirmed A61 workspace update.
            val confirmed2 = agent1.updateWorkspace("local", "/w1", "remote", "/w2-confirmed")
            assertEquals(AgentCwd("remote", "/w2-confirmed"), confirmed2)
            assertEquals(AgentCwd("remote", "/w2-confirmed"), agent1.workspace.value)
            assertEquals("remote", tab1.environmentId.value)
            assertEquals(1, http.count(S.switchLlm.id))

            // Release the stale A35 response -> MUST NOT overwrite /w2-confirmed!
            staleSuccessGate.release.complete(Unit)
            delay(60)
            assertEquals(AgentCwd("remote", "/w2-confirmed"), agent1.workspace.value)
            assertEquals("remote", agent1.environmentId.value)
            assertEquals("remote", tab1.environmentId.value)
            assertEquals(AgentWorkspaceSyncState.Synced, agent1.workspaceSyncState.value)

            // 2. A late A35 failure cannot mark a newer confirmed workspace Unsynced.
            val staleFailGate = SimpleGate()
            var staleFailDelivered = false
            http.a35Handler = {
                if (!staleFailDelivered) {
                    staleFailDelivered = true
                    staleFailGate.entered.complete(Unit)
                    staleFailGate.release.await()
                    throw reportedError(
                        code = BusinessErrorCode.UNAVAILABLE,
                        requestId = "req-stale-fail",
                        effect = BusinessEffect.Unknown,
                    )
                } else {
                    http.backendWorkspace
                }
            }
            stream1.emit(3L)
            withTimeout(5.seconds) { staleFailGate.entered.await() }

            val confirmed3 = agent1.updateWorkspace("remote", "/w2-confirmed", "local", "/w3-confirmed")
            assertEquals(AgentCwd("local", "/w3-confirmed"), confirmed3)
            assertEquals(2, http.count(S.switchLlm.id))

            staleFailGate.release.complete(Unit)
            delay(60)
            assertEquals(AgentCwd("local", "/w3-confirmed"), agent1.workspace.value)
            assertEquals(AgentWorkspaceSyncState.Synced, agent1.workspaceSyncState.value)

            // 3. A directory popup opened while Synced cannot submit after workspace sync is lost.
            val pageTarget = AgentPageActionTarget(tab1, agent1) { root.navigation.value.selectedTab === tab1 }
            val popup = assertNotNull(root.openAgentWorkingDirectoryPopup(pageTarget))
            val workspacePopup = assertIs<WorkspaceDirectoryViewModel>(popup.viewModel)
            withTimeout(5.seconds) {
                workspacePopup.picker.state.first { it.loadState is DirectoryPickerLoadState.Ready }
            }
            http.a35Handler = { throw BusinessCallException(BusinessCallFailure.Unconfirmed) }
            stream1.emit(4L)
            withTimeout(5.seconds) {
                agent1.workspaceSyncState.first { it is AgentWorkspaceSyncState.Unsynced }
            }
            assertEquals(false, workspacePopup.select(workspacePopup.picker, "/w3-edited"))
            assertTrue(workspacePopup.isActive)
            assertEquals(
                "Workspace is unsynced. Retry workspace sync before changing the working directory.",
                workspacePopup.draft.value.error,
            )
            assertEquals(2, http.count(S.switchLlm.id))
            root.dismissPopup(popup)

            // Recover sync before closing tab1, without replaying a write.
            http.a35Handler = null
            agent1.retryWorkspaceSync()
            withTimeout(5.seconds) {
                agent1.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            assertEquals(2, http.count(S.switchLlm.id))

            // 4. Closing tab cancels in-flight A35 AND G39 cleanly.
            val cancelGate = SimpleGate()
            val a35Cancelled = CompletableDeferred<Unit>()
            http.a35Handler = {
                cancelGate.entered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    a35Cancelled.complete(Unit)
                    throw cancelled
                }
            }
            stream1.emit(5L)
            withTimeout(5.seconds) { cancelGate.entered.await() }
            assertEquals(1, http.activeG39Streams)
            assertTrue(http.activeAgentStreams > 0)

            assertTrue(root.closeTab(tab1))
            assertEquals(PersistedSessionLifecycleState.Closed, tab1.lifecycle.value)
            assertEquals(AgentLifecycleState.Closed, agent1.lifecycle.value)
            withTimeout(5.seconds) { a35Cancelled.await() }
            withTimeout(5.seconds) {
                while (http.activeG39Streams > 0 || http.activeAgentStreams > 0) delay(10)
            }

            // Old closed agent's retryWorkspaceSync() is a safe no-op.
            val a35BeforeClosedRetry = http.count("A35")
            val g39BeforeClosedRetry = http.g39Opens
            agent1.retryWorkspaceSync()
            delay(50)
            assertEquals(a35BeforeClosedRetry, http.count("A35"))
            assertEquals(g39BeforeClosedRetry, http.g39Opens)
            assertEquals(2, http.count(S.switchLlm.id))

            // 5. Reopen the tab with a fresh binding and no replay of earlier updates.
            http.a35Handler = null
            http.backendWorkspace = AgentCwd("remote", "/w4-reopened")
            val stream2 = http.enqueueG39Stream(initialNonce = 20L)
            val tab2 = root.openSession(WorkspaceTestSessionId)
            val agent2 = withTimeout(5.seconds) { tab2.rootAgent.first { it != null }!! }
            withTimeout(5.seconds) { tab2.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            withTimeout(5.seconds) { stream2.subscribed.await() }

            assertNotSame(tab1, tab2)
            assertNotSame(agent1, agent2)
            assertEquals(AgentCwd("remote", "/w4-reopened"), agent2.workspace.value)
            assertEquals("remote", tab2.environmentId.value)
            assertEquals(AgentWorkspaceSyncState.Synced, agent2.workspaceSyncState.value)
            assertEquals(1, http.activeG39Streams)

            // Calling retryWorkspaceSync() on the reopened tab only reads A35.
            val a35BeforeReopenRetry = http.count("A35")
            agent2.retryWorkspaceSync()
            withTimeout(5.seconds) {
                while (http.count("A35") <= a35BeforeReopenRetry) delay(10)
            }
            withTimeout(5.seconds) {
                agent2.workspaceSyncState.first { it is AgentWorkspaceSyncState.Synced }
            }
            assertEquals(2, http.count(S.switchLlm.id))

            // Clean close of reopened tab releases all subscriptions.
            assertTrue(root.closeTab(tab2))
            withTimeout(5.seconds) {
                while (http.activeG39Streams > 0 || http.activeAgentStreams > 0) delay(10)
            }
        }
    }
}

private val WorkspaceTestSessionId = AgentId(91)
private val WorkspaceTestChildId = AgentId(92)

private class SimpleGate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
}

private fun reportedError(
    code: BusinessErrorCode,
    requestId: String,
    effect: BusinessEffect,
): BusinessCallException = BusinessCallException(
    BusinessCallFailure.Reported(BusinessError(code, requestId, effect)),
)

private class ScriptedG39Stream(
    private val initialNonce: Long,
    private val beforeFirstFrame: SimpleGate? = null,
) {
    val subscribed = CompletableDeferred<Unit>()
    private val events = Channel<Result<Long>>(Channel.UNLIMITED)

    fun emit(nonce: Long) {
        events.trySend(Result.success(nonce))
    }

    fun fail(error: Throwable) {
        events.trySend(Result.failure(error))
    }

    suspend fun collectInto(emitValue: suspend (Long) -> Unit) {
        beforeFirstFrame?.let { gate ->
            gate.entered.complete(Unit)
            gate.release.await()
        }
        emitValue(initialNonce)
        subscribed.complete(Unit)
        for (event in events) {
            event.fold(
                onSuccess = { emitValue(it) },
                onFailure = { throw it },
            )
        }
    }
}

private sealed interface G39Behavior {
    data class Stream(val stream: ScriptedG39Stream) : G39Behavior
    data class FailImmediately(val error: Throwable) : G39Behavior
}

private class WorkspaceFaultHttpClient(
    private val initialWorkspace: AgentCwd,
    private val defaults: KodexNewSessionSettings = KodexNewSessionSettings(),
    initialRunner: AgentRunnerSettings = AgentRunnerSettings.Responses(
        AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-6.2-sol")),
    ),
) : BusinessHttpClient {
    private val localEnv = EnvironmentDescriptor(
        EnvironmentId("local"), "local", OsPlatform.Linux, "local",
        EnvironmentCapabilities(), EnvironmentStatus.Online,
    )
    private val remoteEnv = EnvironmentDescriptor(
        EnvironmentId("remote"), "remote", OsPlatform.Linux, "remote",
        EnvironmentCapabilities(), EnvironmentStatus.Online,
    )
    private val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    var spawnRequest: SessionSpawnRequest? = null
        private set
    var submittedContent: List<ContentItem>? = null
        private set
    var lastExecutionControl: TurnControl.ReconfigureExecution? = null
        private set
    private val settingsCommit = IndexedAgentCommit(
        0,
        KodexAgentSettings(
            cwd = AgentCwd(initialWorkspace.environmentId, initialWorkspace.path),
            name = "Workspace Session",
            runner = initialRunner,
        ),
        ts,
    )
    private val userCommit = IndexedAgentCommit(
        1,
        StableUserMessage(listOf(ContentItem.InputText("Hello from user"))),
        ts,
    )
    private val assistantCommit = IndexedAgentCommit(
        2,
        StableAssistantMessage(listOf(ContentItem.OutputText("Hello from assistant"))),
        ts,
    )
    private val tokenCommit = IndexedAgentCommit(
        3,
        LlmRequestMeta.Usage(totalTokens = 1_234L),
        ts,
    )
    private val allCommits = listOf(settingsCommit, userCommit, assistantCommit, tokenCommit)
    private val rootCommits = MutableStateFlow(allCommits)
    private val childCommits = MutableStateFlow(allCommits)
    private val childWorkspace = MutableStateFlow(initialWorkspace)
    private val childTail = MutableStateFlow(2)

    fun commitWorkspace(cwd: AgentCwd, runner: AgentRunnerSettings) {
        val index = maxOf(4, childTail.value + 1)
        val settings = (settingsCommit.commit as KodexAgentSettings).copy(cwd = cwd, runner = runner)
        childWorkspace.value = cwd
        childCommits.value = childCommits.value + IndexedAgentCommit(index, settings, ts)
        childTail.value = index
    }

    var backendWorkspace: AgentCwd = initialWorkspace
    var a35Handler: (suspend () -> AgentCwd)? = null
    var executionHandler: (suspend (ReconfigureAgentExecutionRequest) -> ReconfigureAgentExecutionResult)? = null
    var directoryValidation: (DirectoryQuery) -> DirectoryValidationResult = { DirectoryValidationResult.Directory(it.path) }
    val cacheNonceFlow = MutableStateFlow(100L)
    val latestIndexFlow = MutableStateFlow(2)
    val turnStateFlow = MutableStateFlow<TurnState>(TurnState.NotActive)
    val stateFlow = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantFinal)
    val controlsFlow = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    val turnErrorsFlow = MutableSharedFlow<TurnError>(extraBufferCapacity = 32)

    private val routeCounts = MutableStateFlow<List<String>>(emptyList())
    private val g39Queue = ArrayDeque<G39Behavior>()
    private val g39OpensState = MutableStateFlow(0)
    private val activeG39StreamsState = MutableStateFlow(0)
    private val activeAgentStreamsState = MutableStateFlow(0)

    val g39Opens: Int get() = g39OpensState.value
    val activeG39Streams: Int get() = activeG39StreamsState.value
    val activeAgentStreams: Int get() = activeAgentStreamsState.value

    fun count(routeId: String): Int = routeCounts.value.count { it == routeId }

    fun recordA35RetryExhaustionAttempt() {
        // Simulate the normal single HTTP retry before exhaustion in BusinessHttpClientImpl.
        routeCounts.update { it + "A35" }
    }

    fun enqueueG39Stream(
        initialNonce: Long,
        beforeFirstFrame: SimpleGate? = null,
    ): ScriptedG39Stream = ScriptedG39Stream(initialNonce, beforeFirstFrame).also {
        g39Queue.addLast(G39Behavior.Stream(it))
    }

    fun enqueueG39Failure(error: Throwable) {
        g39Queue.addLast(G39Behavior.FailImmediately(error))
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
        mayRetry: () -> Boolean,
    ): R {
        routeCounts.update { it + route.id }
        val isChild = (parameters as? BusinessParameters.Agent)?.agentId == WorkspaceTestChildId
        val commits = if (isChild) childCommits.value else rootCommits.value
        val result: Any = when (route.id) {
            G.getFrontendSettings.id -> CliFrontendSettings()
            G.getSettings.id -> BackendSettings(
                shell = Shell(ShellType.Bash, Path("/bin/bash")),
                contextSources = AgentContextSourceSettings(),
                newSession = defaults,
                sessionTitle = SessionTitleSettings(enabled = false),
                mcpServers = emptyMap(),
            )
            G.listProviders.id, G.getProviderCatalogs.id, G.getMcpServers.id -> emptyList<Nothing>()
            G.listAcpClientConfigs.id -> (defaults.providerConfig as? AgentProviderConfig.Acp)?.let {
                listOf(AcpClientConfig(
                    id = it.clientConfigId,
                    name = "Fixture ACP",
                    environmentId = requireNotNull(defaults.defaultEnvironmentId),
                    command = "fixture",
                    cachedConfigOptions = listOf(AcpConfigOption("mode", "Mode", currentValue = "review")),
                    online = true,
                    updatedAt = ts,
                ))
            }.orEmpty()
            G.getEnvironments.id -> listOf(localEnv, remoteEnv)
            G.unarchiveSession.id -> Unit
            G.isRootAgent.id -> !isChild
            G.listSessionGroupHeads.id -> listOf(
                UnifiedSessionGroupSummary(
                    environmentId = initialWorkspace.environmentId,
                    cwd = initialWorkspace.path,
                    latestUpdatedAt = ts,
                    hasRunning = false,
                    hasDefaultVisible = true,
                    hasArchivedOnly = false,
                    hasScheduledOnly = false,
                    hasArchivedAndScheduled = false,
                ),
            )
            G.spawnSession.id -> {
                spawnRequest = body as SessionSpawnRequest
                SessionSpawnResult.Created(WorkspaceTestSessionId, "fixture-invocation")
            }
            G.listEnvironmentTerminals.id -> emptyList<EnvironmentTerminalSummary>()
            G.listDirectories.id -> {
                val query = body as DirectoryQuery
                DirectoryListResult.Directories(
                    directory = query.path,
                    parentDirectory = "/",
                    children = emptyList(),
                )
            }
            G.validateDirectory.id -> directoryValidation(body as DirectoryQuery)
            S.submit.id -> {
                check(spawnRequest != null)
                val req = body as TurnControlRequests.Submit
                submittedContent = req.content
                val nextIndex = latestIndexFlow.value + 1
                rootCommits.update { it + IndexedAgentCommit(nextIndex, StableUserMessage(req.content), ts) }
                latestIndexFlow.value = nextIndex
                TurnControlAccepted(req.commandId)
            }
            S.stateAt.id -> stateFlow.value
            A.getWorkspace.id -> {
                val handler = a35Handler
                if (isChild) childWorkspace.value else if (handler != null) handler() else backendWorkspace
            }
            S.switchLlm.id -> {
                val req = body as TurnControlRequests.SwitchLlm
                val targetCommits = if (isChild) childCommits else rootCommits
                val targetTail = if (isChild) childTail else latestIndexFlow
                val latestSettings = targetCommits.value.last { it.commit is KodexAgentSettings }.commit as KodexAgentSettings
                lastExecutionControl = TurnControl.ReconfigureExecution(req.commandId, req.targetEpoch, req.intent)
                when (val intent = req.intent) {
                    is ExecutionConfigurationIntent.Patch.AcpOption, is ExecutionConfigurationIntent.Patch.AcpOptions -> {
                        val acp = latestSettings.runner as AgentRunnerSettings.Acp
                        val overrides = acp.providerConfig.configOverrides.toMutableMap()
                        requireNotNull(intent.acpOverrideChanges()).forEach { (id, value) ->
                            if (value == null) overrides.remove(id) else overrides[id] = value
                        }
                        val updatedSettings = latestSettings.copy(
                            runner = acp.copy(providerConfig = acp.providerConfig.copy(configOverrides = overrides)),
                        )
                        val nextIndex = targetTail.value + 1
                        targetCommits.update { it + IndexedAgentCommit(nextIndex, updatedSettings, ts) }
                        targetTail.value = nextIndex
                    }
                    is ExecutionConfigurationIntent.Target, is ExecutionConfigurationIntent.Patch.Workspace,
                    is ExecutionConfigurationIntent.Patch.WorkingDirectory -> {
                        val target = intent as? ExecutionConfigurationIntent.Target
                        val provider = when (val runner = target?.runner) {
                            is ExecutionRunnerTarget.Acp -> AgentProviderConfig.Acp(runner.clientConfigId, runner.configOverrides)
                            is ExecutionRunnerTarget.Responses -> AgentProviderConfig.Responses(
                                providerId = runner.providerId ?: "test-provider",
                                model = runner.model,
                                reasoningEffort = runner.reasoning.effort,
                                serviceTier = runner.serviceTier,
                            )
                            null -> latestSettings.runner.providerConfig
                        }
                        val cwd = when (intent) {
                            is ExecutionConfigurationIntent.Target -> intent.cwd
                            is ExecutionConfigurationIntent.Patch.Workspace -> intent.cwd
                            is ExecutionConfigurationIntent.Patch.WorkingDirectory -> latestSettings.cwd.copy(path = intent.value)
                            else -> error("Expected a workspace intent.")
                        }
                        val compatReq = ReconfigureAgentExecutionRequest(
                            expectNonce = req.targetEpoch?.value?.toString(),
                            targetCwd = cwd,
                            targetProviderConfig = provider,
                        )
                        val handler = executionHandler
                        val outcome = if (handler != null) handler(compatReq) else {
                            if (isChild) childWorkspace.value = compatReq.targetCwd else backendWorkspace = compatReq.targetCwd
                            ReconfigureAgentExecutionResult.Updated(
                                commitIndex = targetTail.value + 1,
                                workspace = compatReq.targetCwd,
                                runner = if (target == null) latestSettings.runner else AgentRunnerSettings.fresh(provider),
                                compacted = false,
                            )
                        }
                        when (outcome) {
                            is ReconfigureAgentExecutionResult.Updated -> {
                                if (isChild) childWorkspace.value = outcome.workspace else backendWorkspace = outcome.workspace
                                val updatedSettings = latestSettings.copy(cwd = outcome.workspace, runner = outcome.runner)
                                val nextIndex = maxOf(targetTail.value + 1, outcome.commitIndex)
                                targetCommits.update { it + IndexedAgentCommit(nextIndex, updatedSettings, ts) }
                                targetTail.value = nextIndex
                            }
                            is ReconfigureAgentExecutionResult.Rejected -> {
                                turnErrorsFlow.tryEmit(
                                    TurnError(req.commandId, "switchLlm", outcome.reason.name, outcome.message ?: outcome.reason.name),
                                )
                            }
                        }
                    }
                    else -> {
                        val nextIndex = targetTail.value + 1
                        targetCommits.update { it + IndexedAgentCommit(nextIndex, latestSettings, ts) }
                        targetTail.value = nextIndex
                    }
                }
                TurnControlAccepted(req.commandId)
            }
            A.summarizeWorkIntervals.id -> emptyList<WorkIntervalSummary>()
            A.countCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryCount
                commits.count { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
            }
            A.getFirstCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                commits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .take(req.limit)
            }
            A.getLastCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                commits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .takeLast(req.limit)
            }
            else -> error("Unexpected route ${route.id}")
        }
        return result as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        if (route == G.getSessionGroupsNonceFlow) {
            g39OpensState.update { it + 1 }
            val behavior = if (g39Queue.isNotEmpty()) g39Queue.removeFirst() else null
            activeG39StreamsState.update { it + 1 }
            try {
                when (behavior) {
                    is G39Behavior.FailImmediately -> throw behavior.error
                    is G39Behavior.Stream -> behavior.stream.collectInto { emit(it as R) }
                    null -> {
                        emit(1L as R)
                        awaitCancellation()
                    }
                }
            } finally {
                activeG39StreamsState.update { it - 1 }
            }
            return@flow
        }

        val isAgentStream = route in setOf<BusinessHttpRoute<*, *, *>>(
            S.headChanges, S.turnState, S.controlsSnapshot, S.turnErrors, G.listEnvironmentTerminalsFlow,
        )
        if (isAgentStream) activeAgentStreamsState.update { it + 1 }
        try {
            when (route) {
                S.headChanges -> {
                    val isChild = (parameters as? BusinessParameters.Agent)?.agentId == WorkspaceTestChildId
                    combine(cacheNonceFlow, if (isChild) childTail else latestIndexFlow) { nonce, tail ->
                        TimelineHead(RevertClock(nonce), tail)
                    }.collect { emit(it as R) }
                }
                S.turnState -> turnStateFlow.collect { emit(it as R) }
                S.controlsSnapshot -> controlsFlow.collect { emit(it as R) }
                S.turnErrors -> emitAll(turnErrorsFlow as Flow<R>)
                G.listEnvironmentTerminalsFlow -> {
                    emit(emptyList<EnvironmentTerminalSummary>() as R)
                    awaitCancellation()
                }
                else -> awaitCancellation()
            }
        } finally {
            if (isAgentStream) activeAgentStreamsState.update { it - 1 }
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()

    override suspend fun followText(
        start: BusinessParameters.Output,
        isCurrent: () -> Boolean,
        apply: (UInt, String) -> Unit,
    ) = awaitCancellation()
}
