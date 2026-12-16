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
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.project
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.SelectProviderToSend
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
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
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val workspaceExecutionBindingTest by testSuite(compartment = { TestCompartment.RealTime }) {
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
            assertNotNull(app.viewModel.submitNewSession(draft.composer.update(" \nfirst ACP message\t ")))
            assertEquals(
                SessionSpawnRequest(AgentCwd("remote", "/remote/project"), AgentProviderConfig.Acp("remote-acp", mapOf("mode" to "code"))),
                http.spawnRequest,
            )
            assertEquals(1, http.count("G45"))
            assertEquals(0, http.count(S.reopenAgent.id))
            assertEquals(listOf(ContentItem.InputText("first ACP message")), http.submittedContent)
            assertEquals(RevertClock(http.cacheNonceFlow.value), http.submissions.single().second.targetEpoch)
        }
    }

    test("a lost G45 receipt is unconfirmed and never opens or submits a guessed root") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"))
        http.afterSpawn = { throw BusinessCallException(BusinessCallFailure.Unconfirmed, G.spawnSession.id) }
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val draft = app.viewModel.newSession
            draft.updateEnvironmentAndDirectory("local", "/local")
            assertNull(draft.submit(draft.composer.update(" \n\t ")))
            assertEquals(0, http.count(G.spawnSession.id))
            val revision = draft.composer.update("keep this prompt")
            val failure = assertFailsWith<BusinessCallException> { draft.submit(revision) }
            assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            assertEquals(1, http.count(G.spawnSession.id))
            assertEquals(0, http.count(A.snapshot.id))
            assertEquals(0, http.count(S.submit.id))
            assertEquals("keep this prompt", draft.composer.state.value.text)
            assertEquals(revision, draft.composer.state.value.revision)
        }
    }

    test("A57 uses the G45 clock before Open finishes and a late 202 leaves later edits intact") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"))
        val opened = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        http.beforeOpen = { opened.complete(Unit); release.await() }
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val draft = app.viewModel.newSession
            draft.updateEnvironmentAndDirectory("local", "/local")
            val revision = draft.composer.update("first")
            val before = http.latestIndexFlow.value
            http.beforeAdmission = {
                opened.await()
                draft.composer.update("later edit")
            }
            try {
                val tab = assertIs<ApplicationTab.BuiltInAgent>(
                    withTimeout(5.seconds) { app.viewModel.submitNewSession(revision) },
                )
                assertEquals(WorkspaceTestSessionId, tab.tab.agentId)
                assertEquals(1, http.count(A.snapshot.id))
                val (target, request) = http.submissions.single()
                assertEquals(WorkspaceTestSessionId, target)
                assertEquals(RevertClock(http.cacheNonceFlow.value), request.targetEpoch)
                assertEquals("later edit", draft.composer.state.value.text)
                assertEquals(before, http.latestIndexFlow.value, "Admission alone has not appended a message")
            } finally {
                release.complete(Unit)
            }
        }
    }

    test("A57 retries preserve the root and command identity only for the unchanged draft") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"))
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val draft = app.viewModel.newSession
            draft.updateEnvironmentAndDirectory("local", "/local")
            val revision = draft.composer.update("first")
            http.beforeAdmission = { throw BusinessCallException(BusinessCallFailure.Unconfirmed, S.submit.id) }
            repeat(2) {
                val failure = assertFailsWith<BusinessCallException> { draft.submit(revision) }
                assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
                assertEquals("first", draft.composer.state.value.text)
                assertEquals(revision, draft.composer.state.value.revision)
            }
            assertEquals(2, http.submissions.size)
            assertEquals(http.submissions.first(), http.submissions.last())
            val edited = draft.composer.update("  edited  ")
            http.beforeAdmission = {}
            assertEquals(WorkspaceTestSessionId, assertNotNull(draft.submit(edited)).agentId)
            assertEquals(1, http.count(G.spawnSession.id))
            assertEquals(3, http.submissions.size)
            assertTrue(http.submissions.all { (id, request) ->
                id == WorkspaceTestSessionId && request.targetEpoch == RevertClock(http.cacheNonceFlow.value)
            })
            assertNotEquals(http.submissions.first().second.commandId, http.submissions.last().second.commandId)
            assertEquals(listOf(ContentItem.InputText("edited")), http.submittedContent)
            assertEquals("", draft.composer.state.value.text)
            assertNull(draft.submit(edited))
            assertEquals(1, http.count(G.spawnSession.id))
        }
    }

    for (change in listOf("cwd", "provider", "close")) {
        test("changing $change detaches the pending first submit") {
            val http = WorkspaceFaultHttpClient(AgentCwd("local", "/local"))
            withFrontendApplication(httpFrontendServices(http)) { app ->
                val draft = app.viewModel.newSession
                draft.updateEnvironmentAndDirectory("local", "/local")
                val revision = draft.composer.update("retry me")
                http.beforeAdmission = { throw BusinessCallException(BusinessCallFailure.NotSent, S.submit.id) }
                val failure = assertFailsWith<BusinessCallException> { draft.submit(revision) }
                assertEquals(BusinessCallFailure.NotSent, failure.failure)
                val (firstRoot, first) = http.submissions.single()
                when (change) {
                    "cwd" -> draft.updateWorkingDirectory("/local/other")
                    "provider" -> {
                        withTimeout(5.seconds) { draft.settings.first { it.cwd == AgentCwd("local", "/local") } }
                        val config = AgentProviderConfig.Responses("test-provider", OpenAiModelId("gpt-6.2-sol"))
                        draft.updateModelConfiguration(config.providerId, config.model, config.reasoningEffort, config.serviceTier)
                    }
                    "close" -> draft.detachFirstSubmit(firstRoot)
                }
                http.beforeAdmission = {}
                val next = assertNotNull(draft.submit(revision))
                assertEquals(2, http.count(G.spawnSession.id))
                assertNotEquals(firstRoot, next.agentId)
                assertEquals(next.agentId, http.submissions.last().first)
                assertNotEquals(first.commandId, http.submissions.last().second.commandId)
                assertEquals("", draft.composer.state.value.text)
            }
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
        val http = WorkspaceFaultHttpClient(
            original,
            KodexNewSessionSettings(defaultEnvironmentId = "local", providerConfig = acp),
            initialRunner = AgentRunnerSettings.fresh(acp),
        )
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val tab = app.viewModel.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.agent.first { it != null }!! }
            val initial = agent.settings.value.cwd
            val staged = AgentCwd("remote", "/staged/")
            val canonical = staged.copy(path = "/staged")
            agent.composer.update("keep this draft")
            assertEquals(staged, agent.updateWorkspace(initial.environmentId, initial.path, staged.environmentId, staged.path))
            assertEquals(staged, agent.pendingWorkspace.value)
            assertEquals(initial, agent.settings.value.cwd)
            assertEquals(acp, agent.settings.value.runner.providerConfig)
            assertEquals(0, http.count(S.switchLlm.id))
            withTimeout(5.seconds) {
                agent.runtimeConfiguration.state.first { it.runner == RuntimeRunnerConfiguration.Unselected("remote") }
                agent.composer.state.first { !it.submitEnabled }
                assertEquals("Remote host", agent.environment.first { it?.environmentId?.value == "remote" }?.displayName)
            }
            agent.composer.submit(agent.composer.state.value.revision)
            assertEquals("keep this draft", agent.composer.state.value.text)
            assertNull(http.submittedContent)

            agent.cancelPendingWorkspace()
            assertNull(agent.pendingWorkspace.value)
            assertEquals(initial, agent.settings.value.cwd)
            withTimeout(5.seconds) {
                assertEquals("Local host", agent.environment.first { it?.environmentId?.value == "local" }?.displayName)
                agent.composer.state.first { it.submitEnabled }
            }
            assertEquals("keep this draft", agent.composer.state.value.text)
            assertEquals(0, http.count(S.switchLlm.id))
            agent.updateWorkspace(initial.environmentId, initial.path, staged.environmentId, staged.path)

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
                ReconfigureAgentExecutionResult.Updated(http.latestIndexFlow.value, canonical, AgentRunnerSettings.fresh(provider))
            }
            http.directoryValidation = { query ->
                assertEquals(DirectoryQuery(staged.path, "", staged.environmentId), query)
                DirectoryValidationResult.Directory(canonical.path)
            }
            assertEquals(RuntimeConfigurationResult.Applied, agent.runtimeConfiguration.select(selection))
            assertEquals(2, http.count(S.switchLlm.id))
            withTimeout(5.seconds) {
                agent.settings.first { it.cwd == canonical }
                agent.pendingWorkspace.first { it == null }
                agent.composer.state.first { it.submitEnabled }
            }
            assertEquals(1, withTimeout(5.seconds) { http.catalogOpens.first { it > 0 } })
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
                agent.settings.first { it.cwd == external }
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
                assertEquals(initial, agent.settings.value.cwd)
                assertEquals("local", tab.environmentId.value)
                val previousRevision = assertIs<SessionSettingsDataState.Available>(settingsSource.state.value).snapshot.revision
                val model = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("child-after-move"))
                http.commitWorkspace(updated, AgentRunnerSettings.fresh(model))
                withTimeout(5.seconds) {
                    agent.settings.first { it.cwd == updated }
                    tab.environmentId.first { it == "remote" }
                    agent.environment.first { it?.environmentId?.value == "remote" }
                    val snapshot = settingsSource.state.first {
                        it is SessionSettingsDataState.Available && it.snapshot.settings.cwd == updated
                    } as SessionSettingsDataState.Available
                    assertEquals(model, snapshot.snapshot.settings.runner.providerConfig)
                    assertTrue(snapshot.snapshot.revision > previousRevision)
                }
                val root = app.viewModel.openSession(WorkspaceTestSessionId)
                assertEquals(initial, root.settings.value.cwd)
                val groups = http.unary(G.readCatalog, Unit, CatalogReadQuery.GroupsOnly) { true }
                val group = (groups as CatalogReadResult.GroupsOnly).groups.single()
                assertEquals(initial.environmentId, group.environmentId)
                assertEquals(initial.path, group.cwd)
            } finally {
                settingsSource.close()
            }
        }
    }
    test("model reconfiguration distinguishes rejection, cancellation and success through metadata snapshots") {
        val originalWorkspace = AgentCwd("local", "/workspace")
        val http = WorkspaceFaultHttpClient(originalWorkspace)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = originalWorkspace.path) { app ->
            val tab = app.viewModel.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.agent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            val vm = agent.runtimeConfiguration
            val selection = RuntimeMenuSelection.ResponsesModel(
                null, OpenAiModelId("reconfigured"), ReasoningEffort.High, ServiceTier.Fast,
            )
            val originalRunner = agent.settings.value.runner
            val applied = assertIs<AgentProviderConfig.Responses>(originalRunner.providerConfig)
            for (providerId in listOf(applied.providerId, null)) {
                assertEquals(RuntimeConfigurationResult.Applied, vm.select(RuntimeMenuSelection.ResponsesModel(
                    providerId, applied.model, applied.reasoningEffort, applied.serviceTier,
                )))
            }
            assertEquals(0, http.count(S.switchLlm.id))

            val busy = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Server busy")
            http.executionHandler = { busy }
            val rejection = assertIs<RuntimeConfigurationResult.Rejected>(vm.select(selection))
            assertEquals(busy.reason, rejection.rejection.reason)
            assertContains(rejection.message, checkNotNull(busy.message))
            assertContains(rejection.message, checkNotNull(http.lastExecutionControl).commandId)
            assertEquals(originalRunner, agent.settings.value.runner)
            assertEquals(originalWorkspace, agent.settings.value.cwd)
            assertEquals(1, http.count(S.switchLlm.id))

            val cancellation = CancellationException("Configuration caller cancelled")
            http.executionHandler = { throw cancellation }
            val observed = assertFailsWith<CancellationException> { vm.select(selection) }
            assertSame(cancellation, generateSequence(observed as Throwable) { it.cause }.last())
            assertEquals(2, http.count(S.switchLlm.id))

            http.executionHandler = { request ->
                assertEquals(originalWorkspace, request.targetCwd)
                val runner = assertIs<AgentProviderConfig.Responses>(request.targetProviderConfig)
                assertEquals(selection.model, runner.model)
                assertEquals(selection.tier, runner.serviceTier)
                ReconfigureAgentExecutionResult.Updated(http.latestIndexFlow.value, originalWorkspace, AgentRunnerSettings.fresh(runner))
            }
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(selection))
            assertEquals(3, http.count(S.switchLlm.id))
        }
    }

    test("workspace picker retains its original A61 target across failed, cancelled and successful attempts") {
        val original = AgentCwd("local", "/workspace")
        val http = WorkspaceFaultHttpClient(original)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = original.path) { app ->
            val root = app.viewModel
            val tab = root.openSession(WorkspaceTestSessionId)
            val agent = withTimeout(5.seconds) { tab.agent.first { it != null }!! }
            withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
            val target = AgentPageActionTarget(tab, agent) { root.navigation.value.selectedTab === tab }
            val popup = assertNotNull(root.openAgentWorkingDirectoryPopup(target))
            val picker = assertIs<WorkspaceDirectoryViewModel>(popup.viewModel)

            val busyMessage = "Cannot reconfigure execution while a turn is running."
            http.executionHandler = { ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, busyMessage) }
            assertEquals(false, picker.select(picker.picker, "/busy"))
            val diagnostic = assertNotNull(picker.draft.value.error)
            assertContains(diagnostic, busyMessage)
            assertContains(diagnostic, checkNotNull(http.lastExecutionControl).commandId)
            assertEquals(original, agent.settings.value.cwd)
            assertSame(popup, root.popup.value)

            val unexpected = IllegalStateException("Workspace transport failure")
            http.executionHandler = { throw unexpected }
            assertEquals(false, picker.select(picker.picker, "/failure"))
            assertContains(assertNotNull(picker.draft.value.error), checkNotNull(unexpected.message))

            val cancellation = CancellationException("Workspace submission cancelled")
            http.executionHandler = { throw cancellation }
            val observed = assertFailsWith<CancellationException> { picker.select(picker.picker, "/cancelled") }
            assertSame(cancellation, generateSequence(observed as Throwable) { it.cause }.last())
            assertEquals(false, picker.draft.value.submitting)
            assertSame(popup, root.popup.value)

            http.executionHandler = null
            assertTrue(picker.select(picker.picker, "/confirmed"))
            withTimeout(5.seconds) { agent.settings.first { it.cwd == AgentCwd("local", "/confirmed") } }
            assertEquals(AgentCwd("local", "/confirmed"), agent.settings.value.cwd)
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
            val agent = withTimeout(5.seconds) { tab.agent.first { it != null }!! }
            val runner = agent.settings.value.runner
            withTimeout(5.seconds) { agent.updateWorkingDirectory("../project") }
            withTimeout(5.seconds) { agent.settings.first { it.cwd == canonical } }
            assertEquals(canonical, agent.settings.value.cwd)
            assertEquals(runner, agent.settings.value.runner)
            assertEquals(ExecutionConfigurationIntent.Patch.WorkingDirectory("../project"), http.lastExecutionControl?.intent)
            assertEquals(1, http.count(S.switchLlm.id))
        }
    }

    test("root and child metadata share G87 and a transient read does not replace the binding") {
        val http = WorkspaceFaultHttpClient(AgentCwd("local", "/workspace"))
        withFrontendApplication(httpFrontendServices(http)) { app ->
            val first = assertIs<RpcAgentTab>(app.viewModel.openSession(WorkspaceTestSessionId))
            val second = app.viewModel.openSession(AgentId(93))
            val child = app.viewModel.openAgent(WorkspaceTestChildId)
            val agent = assertNotNull(first.agent.value)
            val settings = RpcSessionSettingsSource(first, this)
            try {
                withTimeout(5.seconds) {
                    first.name.first { it == "Persisted title" }
                    second.name.first { it == "Persisted title" }
                    child.parentNameFlow.first { it == "Persisted title" }
                    http.catalogChanges.subscriptionCount.first { it > 0 }
                }
                assertEquals(1, http.catalogOpens.value)

                val failedReads = MutableStateFlow(0)
                http.sessionNameRead = {
                    failedReads.update { it + 1 }
                    throw BusinessCallException(BusinessCallFailure.Transient)
                }
                http.catalogChanges.emit(1L)
                // The selected child refreshes its parent name in the same G121 read.
                withTimeout(5.seconds) { failedReads.first { it >= 1 } }
                assertTrue(http.tabReads.value.any { it.toSet() == setOf(WorkspaceTestChildId, WorkspaceTestSessionId) })
                assertEquals("Persisted title", first.name.value)
                assertSame(agent, first.agent.value)
                assertEquals(PersistedSessionLifecycleState.Open, first.lifecycle.value)

                // A head update must not observe a different server-side title without a catalog signal.
                http.sessionNameRead = { "Generated title" }
                http.latestIndexFlow.value += 1
                withTimeout(5.seconds) { first.current().head.first { it.headIndex == http.latestIndexFlow.value } }
                assertEquals("Persisted title", first.name.value)

                val failure = io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome.Failure
                val archivedLifecycle = SessionLifecycle.Archived(Instant.fromEpochMilliseconds(1_700_000_000_000L))
                http.completions.value = mapOf(WorkspaceTestChildId to failure)
                http.lifecycles.value = mapOf(WorkspaceTestSessionId to archivedLifecycle)
                http.errors.value = mapOf(WorkspaceTestSessionId to true, WorkspaceTestChildId to true)
                http.catalogChanges.emit(2L)
                withTimeout(5.seconds) {
                    child.parentNameFlow.first { it == "Generated title" }
                    child.completionStatus.first { it == failure }
                    child.hasError.first { it }
                }
                assertTrue(app.viewModel.selectTab(first))
                withTimeout(5.seconds) {
                    first.name.first { it == "Generated title" }
                    first.sessionLifecycle.first { it == archivedLifecycle }
                    first.hasError.first { it }
                    settings.state.first { (it as? SessionSettingsDataState.Available)?.snapshot?.sessionName == "Generated title" }
                }
                assertTrue(app.viewModel.selectTab(second))
                withTimeout(5.seconds) {
                    second.name.first { it == "Generated title" }
                }
                assertNull(first.completionStatus.value)
                assertNull(child.sessionLifecycle.value)
                assertSame(agent, first.agent.value)
                assertEquals(1, http.catalogOpens.value)

                // No G87 frame is emitted by the stub for this local rename.
                first.rename("Manual title")
                withTimeout(5.seconds) { first.name.first { it == "Manual title" } }
                assertEquals("Generated title", second.name.value)
            } finally {
                settings.close()
            }
        }
    }
}

private val WorkspaceTestSessionId = AgentId(91)
private val WorkspaceTestChildId = AgentId(92)

private class WorkspaceFaultHttpClient(
    private val initialWorkspace: AgentCwd,
    private val defaults: KodexNewSessionSettings = KodexNewSessionSettings(),
    initialRunner: AgentRunnerSettings = AgentRunnerSettings.Responses(
        AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-6.2-sol")),
    ),
) : BusinessHttpClient {
    private val localEnv = EnvironmentDescriptor(
        EnvironmentId("local"), "Local host", OsPlatform.Linux, "local",
        EnvironmentStatus.Online,
    )
    private val remoteEnv = EnvironmentDescriptor(
        EnvironmentId("remote"), "Remote host", OsPlatform.Linux, "remote",
        EnvironmentStatus.Online,
    )
    private val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    var spawnRequest: SessionSpawnRequest? = null
        private set
    val submissions = mutableListOf<Pair<AgentId, TurnControlRequests.Submit>>()
    val submittedContent: List<ContentItem>? get() = submissions.lastOrNull()?.second?.content
    var afterSpawn: () -> Unit = {}
    var beforeOpen: suspend () -> Unit = {}
    var beforeAdmission: suspend () -> Unit = {}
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
    private val childTail = MutableStateFlow(allCommits.last().index)

    fun commitWorkspace(cwd: AgentCwd, runner: AgentRunnerSettings) {
        val index = maxOf(4, childTail.value + 1)
        val settings = (settingsCommit.commit as KodexAgentSettings).copy(cwd = cwd, runner = runner)
        childCommits.value = childCommits.value + IndexedAgentCommit(index, settings, ts)
        childTail.value = index
    }

    var executionHandler: (suspend (ReconfigureAgentExecutionRequest) -> ReconfigureAgentExecutionResult)? = null
    var directoryValidation: (DirectoryQuery) -> DirectoryValidationResult = { DirectoryValidationResult.Directory(it.path) }
    val cacheNonceFlow = MutableStateFlow(100L)
    val latestIndexFlow = MutableStateFlow(allCommits.last().index)
    val turnStateFlow = MutableStateFlow<TurnState>(TurnState.NotActive)
    val stateFlow = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantFinal)
    val controlsFlow = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    val turnErrorsFlow = MutableSharedFlow<AgentTurnError>(extraBufferCapacity = 16)

    private val routeCounts = MutableStateFlow<List<String>>(emptyList())
    val catalogChanges = MutableSharedFlow<Long>()
    val catalogOpens = MutableStateFlow(0)
    val tabReads = MutableStateFlow<List<List<AgentId>>>(emptyList())
    val completions = MutableStateFlow<Map<AgentId, io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome>>(emptyMap())
    val lifecycles = MutableStateFlow<Map<AgentId, SessionLifecycle>>(emptyMap())
    val errors = MutableStateFlow<Map<AgentId, Boolean>>(emptyMap())
    private val sessionNames = MutableStateFlow<Map<AgentId, String>>(emptyMap())
    var sessionNameRead: suspend (AgentId) -> String? = { "Persisted title" }

    fun count(routeId: String): Int = routeCounts.value.count { it == routeId }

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
        suspend fun tab(id: AgentId): TabLookup.Found {
            val child = id == WorkspaceTestChildId
            return TabLookup.Found(
                agentId = id,
                parentAgentId = WorkspaceTestSessionId.takeIf { child },
                rootAgentId = if (child) WorkspaceTestSessionId else id,
                name = if (child) "Worker" else sessionNames.value[id] ?: sessionNameRead(id),
                cwd = initialWorkspace,
                running = false,
                completionStatus = if (child) completions.value[id] else null,
                lifecycle = if (child) null else lifecycles.value[id] ?: SessionLifecycle.Active,
                hasError = errors.value[id] == true,
            )
        }
        val result: Any = when (route.id) {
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
            "A66" -> io.github.stream29.kodex.rpc.models.AgentReopenReceipt(
                (parameters as io.github.stream29.kodex.rpc.contract.http.BusinessParameters.Agent).agentId, true,
            )
            G.readTabs.id -> {
                val ids = (body as TabsQuery).agentIds
                tabReads.update { it + listOf(ids) }
                TabsSnapshot(ids.map { tab(it) })
            }
            A.renameSession.id -> {
                val id = (parameters as BusinessParameters.Agent).agentId
                sessionNames.update { it + (id to (body as BusinessRequests.RenameSession).name) }
            }
            G.readCatalog.id -> (body as CatalogReadQuery).project(listOf(
                UnifiedSessionEntry(
                    rootAgentId = WorkspaceTestSessionId, name = "Workspace Session",
                    environmentId = initialWorkspace.environmentId,
                    cwd = initialWorkspace.path,
                    lifecycle = SessionLifecycle.Active, createdAt = ts, updatedAt = ts,
                    running = false, hasError = false, hasPendingAsk = false, awaitingEvent = false,
                    environmentOnline = true,
                ),
            ))
            G.spawnSession.id -> {
                spawnRequest = body as SessionSpawnRequest
                val n = count(G.spawnSession.id)
                val root = AgentId(WorkspaceTestSessionId.value + 2 * (n - 1))
                val created = SessionSpawnResult.Created(root, "fixture-invocation-$n", RevertClock(cacheNonceFlow.value))
                afterSpawn()
                created
            }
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
                submissions += (parameters as BusinessParameters.Agent).agentId to req
                beforeAdmission()
                TurnControlAccepted(req.commandId)
            }
            A.snapshot.id, A.history.id -> {
                val id = (parameters as BusinessParameters.Agent).agentId
                val at = TimelineHead(RevertClock(cacheNonceFlow.value), if (isChild) childTail.value else latestIndexFlow.value)
                val selected = if (body is AgentSnapshotQuery.Open) {
                    beforeOpen()
                    tab(id)
                } else null
                val fixture = RpcProjectionFixture(
                    id, at, commits, stateFlow.value, selected, parentName = selected?.parentAgentId?.let { tab(it).name },
                )
                if (route == A.snapshot) fixture.snapshot(body as AgentSnapshotQuery)
                else fixture.history(body as AgentHistoryQuery)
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
                            ReconfigureAgentExecutionResult.Updated(
                                commitIndex = targetTail.value + 1,
                                workspace = compatReq.targetCwd,
                                runner = if (target == null) latestSettings.runner else AgentRunnerSettings.fresh(provider),
                                compacted = false,
                            )
                        }
                        when (outcome) {
                            is ReconfigureAgentExecutionResult.Updated -> {
                                val updatedSettings = latestSettings.copy(cwd = outcome.workspace, runner = outcome.runner)
                                val nextIndex = maxOf(targetTail.value + 1, outcome.commitIndex)
                                targetCommits.update { it + IndexedAgentCommit(nextIndex, updatedSettings, ts) }
                                targetTail.value = nextIndex
                            }
                            is ReconfigureAgentExecutionResult.Rejected -> {
                                turnErrorsFlow.tryEmit(
                                    AgentTurnError(
                                        (parameters as BusinessParameters.Agent).agentId,
                                        TurnError(req.commandId, "switchLlm", outcome.reason.name, outcome.message ?: outcome.reason.name),
                                    ),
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
            else -> error("Unexpected route ${route.id}")
        }
        return result as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        if (route == G.unifiedSessionCatalogNonce) {
            catalogOpens.update { it + 1 }
            catalogChanges.collect { emit(it as R) }
        }
        when (route) {
            G.getFrontendSettingsFlow -> emit(CliFrontendSettings() as R)
            G.getSettingsFlow -> emit(BackendSettings(
                contextSources = AgentContextSourceSettings(),
                newSession = defaults,
                sessionTitle = SessionTitleSettings(),
                mcpServers = emptyMap(),
            ) as R)
            G.getProvidersFlow, G.getMcpServersFlow -> emit(emptyList<Nothing>() as R)
            G.getEnvironmentsFlow -> emit(listOf(localEnv, remoteEnv) as R)
            G.getProviderCatalogsFlow -> emit(listOf(ProviderCatalogEntry(
                provider = ProviderSummary(
                    id = "test-provider", label = "Test", protocol = ProviderProtocol.ChatGptOAuth,
                    capabilities = setOf(ProviderCapability.Llm), compactionStrategy = ProviderCompactionStrategy.RemoteV2,
                    updatedAt = kotlin.time.Instant.fromEpochSeconds(0),
                ),
                baseModels = io.github.stream29.kodex.openai.BuiltInModelCatalog,
                catalogStatus = io.github.stream29.kodex.openai.ModelCatalogStatus(
                    io.github.stream29.kodex.openai.ModelCatalogSource.BuiltIn, io.github.stream29.kodex.openai.BuiltInModelCatalog.size,
                ),
            )) as R)
            S.headChanges -> {
                val isChild = (parameters as? BusinessParameters.Agent)?.agentId == WorkspaceTestChildId
                combine(cacheNonceFlow, if (isChild) childTail else latestIndexFlow) { nonce, tail ->
                    TimelineHead(RevertClock(nonce), tail)
                }.collect { emit(it as R) }
            }
            S.turnState -> turnStateFlow.collect { emit(it as R) }
            S.controlsSnapshot -> controlsFlow.collect { emit(it as R) }
            G.turnErrors -> emitAll(turnErrorsFlow as Flow<R>)
            G.listEnvironmentTerminalsFlow -> {
                emit(emptyList<Nothing>() as R)
                awaitCancellation()
            }
            else -> awaitCancellation()
        }
        awaitCancellation()
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()

}
