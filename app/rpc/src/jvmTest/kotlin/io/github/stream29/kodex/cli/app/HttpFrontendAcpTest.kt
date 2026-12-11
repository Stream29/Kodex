package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDialog
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.rpc.RpcAgentViewModel
import io.github.stream29.kodex.cli.rpc.RpcSessionSettingsSource
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as Agent
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as Stateless
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.io.files.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val httpFrontendAcpTest by testSuite {
    test("the HTTP application binds the unified catalogs, workspace options, and Providers Settings ACP clients") {
        val requests = mutableListOf<String>()
        var profile = AcpClientConfig(
            id = "test-client", name = "Test client", environmentId = "desktop", environmentName = "desktop",
            command = "fixture-acp", defaults = mapOf("model" to "initial"), online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val client = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R = when (route) {
                Global.getFrontendSettings -> CliFrontendSettings()
                Global.getSettings -> testBackendSettings()
                Global.listProviders, Global.getProviderCatalogs, Global.getMcpServers, Global.getEnvironments -> emptyList<Nothing>()
                Global.listDirectories -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
                Global.listSessionGroupHeads -> emptyList<Nothing>()
                Global.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                Global.listAcpClientConfigs -> listOf(profile)
                Global.upsertAcpClientConfig -> {
                    val update = body as BusinessRequests.UpsertAcpClientConfig
                    assertEquals(profile.id, update.id)
                    profile.copy(defaults = update.defaults).also { profile = it }
                }
                else -> error("Unexpected call ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
                if (route === Global.unifiedSessionCatalogNonce) {
                    requests += "catalog changes"
                    emit(0L as R)
                }
                awaitCancellation()
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
            override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
                error("Unexpected output request")
        }

        withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val sessions = assertNotNull(root.sessionCatalog)
            val tasks = assertNotNull(root.tasksCatalog)
            val observeSessions = launch { sessions.observeGroups(flow { emit(null) }) { throw it } }
            val observeTasks = launch { tasks.observeTasks { throw it } }
            try {
                assertTrue(sessions.state.first { it.groups != null }.groups.orEmpty().isEmpty())
                assertEquals(4, tasks.state.first { it.groups != null }.groups?.size)
                val directory = root.openWorkingDirectoryPopup(root.newSession)
                val picker = assertIs<WorkspaceDirectoryViewModel>(directory.viewModel)
                assertTrue(picker.environments.value.isEmpty())
                assertTrue(root.dismissPopup(directory))
            } finally {
                observeSessions.cancelAndJoin()
                observeTasks.cancelAndJoin()
            }
            assertEquals(listOf("catalog changes"), requests)

            val popup = root.openSettingsPopup(null, SettingsPage.Providers)
            val child = popup.viewModel.global.providersSettings
            val initial = child.state.first { !it.acpClientsLoading && it.acpClients.isNotEmpty() }.acpClients.single()
            assertEquals(profile, initial)
            val names = assertNotNull(sessions.acpClientNames)
            assertEquals(mapOf(profile.id to profile.name), names.first { it.isNotEmpty() })
            child.openEditAcpClient(initial.id)
            val editing = assertIs<ProvidersSettingsDialog.EditAcpClient>(child.state.value.dialog)
            child.updateAcpClientDraft(editing.token) { it.copy(defaults = mapOf("model" to "updated")) }
            child.saveAcpClientDraft(editing.token)
            child.state.first { it.acpClients.singleOrNull()?.defaults?.get("model") == "updated" }
            assertEquals(mapOf("model" to "updated"), profile.defaults)
            assertTrue(root.dismissPopup(popup))
        }
    }

    test("ACP runner sessions enable canRevertAndFork on history views, allow revert/fork, rename, and surface turn errors to toasts") {
        withExecutionFixture(AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client"))) { app, agent, fixture ->
            assertTrue(agent.history.canRevertAndFork.value)
            assertTrue(agent.historyIndex.canRevertAndFork.value)
            val requestId = agent.requestHistoryRevert(1, 1L)
            assertEquals(AgentHistoryActionState.ConfirmRevert(requestId, 1, 1L), agent.historyAction.value)
            agent.dismissHistoryRevert(requestId)
            assertEquals(AgentId(99), agent.forkHistory(1, 1L))
            assertEquals(listOf(1 to 1L), fixture.forkedAt)
            agent.revertHistory(1, 1L)
            assertEquals(listOf(1 to 1L), fixture.revertedAt)
            agent.rename("Renamed ACP")
            assertEquals(listOf("Renamed ACP"), fixture.renamedTo)

            fixture.emitError(TurnError("cmd-toast", "switchLlm", "AgentBusy", "Cannot switch right now"))
            val toast = app.toasts.first { list -> list.any { it.severity == FrontendToastSeverity.Error } }
                .first { it.severity == FrontendToastSeverity.Error }
            assertContains(toast.message, "Cannot switch right now")
        }
    }

    test("bound ACP config projects live observations separately and submits async 202 configuration intents") {
        val known = AcpConfigOption("model", "Model", "model", currentValue = "last-model")
        val runner = AgentRunnerSettings.Acp(
            AgentProviderConfig.Acp("test-client"),
            lastKnownConfigOptions = listOf(known),
        )
        withExecutionFixture(runner) { _, agent, fixture ->
            val runtime = agent.runtimeConfiguration
            val projected = assertIs<RuntimeRunnerConfiguration.Acp>(runtime.state.value.runner)
            assertEquals(listOf(known), projected.lastKnownConfigOptions)
            assertTrue(projected.configOptions.isEmpty())
            var current = true
            val settings = RpcSessionSettingsSource(agent, this, { current }, canRenameSession = true)
            try {
                val snapshot = assertIs<SessionSettingsDataState.Available>(settings.state.value).snapshot
                assertEquals(runner, snapshot.settings.runner)
                assertTrue(snapshot.liveAcpConfigOptions.isEmpty())
                assertNotNull(settings.controlsSnapshot.value)

                val runtimeChange = async { runtime.select(RuntimeMenuSelection.AcpOption("model", "new-model")) }
                val pending = runtime.state.first { it.executionConfigurationQueued }
                assertNotNull(pending.pendingConfigurationLabel)
                settings.state.first { (it as? SessionSettingsDataState.Available)?.snapshot?.executionConfigurationQueued == true }
                assertFalse(runtimeChange.isCompleted)
                assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("model", "new-model"), fixture.switches.single().intent)
                fixture.rejectLatest()
                val rejected = assertIs<RuntimeConfigurationResult.Rejected>(runtimeChange.await())
                assertEquals(ReconfigureAgentExecutionRejection.AgentBusy, rejected.rejection.reason)

                val stale = settings.submitExecutionConfiguration(
                    snapshot.revision + 1, "cmd-stale", ExecutionConfigurationIntent.Patch.AcpOption("model", "stale"),
                )
                assertNull(stale)
                assertEquals(1, fixture.switches.size)

                val batch = ExecutionConfigurationIntent.Patch.AcpOptions(
                    mapOf("model" to "settings-model", "mode" to null),
                )
                val accepted = settings.submitExecutionConfiguration(snapshot.revision, "cmd-settings", batch)
                assertEquals(TurnControlAccepted("cmd-settings"), accepted)
                assertEquals(batch, fixture.switches.last().intent)
                assertEquals(RevertClock(1L), fixture.switches.last().targetEpoch)

                current = false
                assertNull(
                    settings.submitExecutionConfiguration(
                        snapshot.revision, "cmd-closed", ExecutionConfigurationIntent.Patch.AcpOption("model", "closed"),
                    ),
                )
                assertEquals(2, fixture.switches.size)
            } finally {
                settings.close()
            }
            assertNull(settings.controlsSnapshot.value)
        }
    }

    test("runtime uses patches for same-model effort and tier edits and targets for explicit switches") {
        val provider = AgentProviderConfig.Responses("provider", OpenAiModelId("current"), ReasoningEffort.High)
        val runner = AgentRunnerSettings.Responses(
            provider, reasoningSummary = ReasoningSummary.Detailed, reasoningContext = ReasoningContext.AllTurns,
        )
        withExecutionFixture(runner) { _, agent, fixture ->
            fixture.rejectImmediately = true
            val runtime = agent.runtimeConfiguration
            runtime.updateModelConfiguration(null, provider.model, ReasoningEffort.XHigh, ServiceTier.Default)
            runtime.updateModelConfiguration(provider.providerId, provider.model, provider.reasoningEffort, ServiceTier.Fast)
            assertEquals(
                listOf(
                    ExecutionConfigurationIntent.Patch.ReasoningOptions(runner.reasoning.copy(effort = ReasoningEffort.XHigh)),
                    ExecutionConfigurationIntent.Patch.Tier(ServiceTier.Fast),
                ),
                fixture.switches.map { it.intent },
            )
            val otherModel = OpenAiModelId("other")
            runtime.updateModelConfiguration(provider.providerId, otherModel, provider.reasoningEffort, ServiceTier.Default)
            runtime.updateModelConfiguration("other-provider", provider.model, provider.reasoningEffort, ServiceTier.Default)
            val targets = fixture.switches.drop(2).map { assertIs<ExecutionConfigurationIntent.Target>(it.intent) }
            assertEquals(
                listOf(otherModel to provider.providerId, provider.model to "other-provider"),
                targets.map {
                    val r = assertIs<ExecutionRunnerTarget.Responses>(it.runner)
                    r.model to r.providerId
                },
            )

            val settings = RpcSessionSettingsSource(agent, this, { true }, canRenameSession = true)
            try {
                val snapshot = assertIs<SessionSettingsDataState.Available>(settings.state.value).snapshot
                val writesBefore = fixture.switches.size
                assertNull(settings.submitExecutionConfiguration(
                    snapshot.revision, "cmd-acp-options", ExecutionConfigurationIntent.Patch.AcpOptions(mapOf("mode" to "code")),
                ))
                assertEquals(writesBefore, fixture.switches.size)
                val patchAccepted = settings.submitExecutionConfiguration(
                    snapshot.revision, "cmd-model", ExecutionConfigurationIntent.Patch.Model(otherModel),
                )
                assertEquals(TurnControlAccepted("cmd-model"), patchAccepted)
                assertEquals(ExecutionConfigurationIntent.Patch.Model(otherModel), fixture.switches.last().intent)

                val otherCwd = snapshot.settings.cwd.copy(path = "/another-workspace")
                val targetIntent = ExecutionConfigurationIntent.Target(
                    otherCwd,
                    ExecutionRunnerTarget.Responses(
                        model = provider.model,
                        providerId = provider.providerId,
                        reasoning = runner.reasoning,
                        serviceTier = ServiceTier.Fast,
                    ),
                )
                val targetAccepted = settings.submitExecutionConfiguration(snapshot.revision, "cmd-cwd", targetIntent)
                assertEquals(TurnControlAccepted("cmd-cwd"), targetAccepted)
                assertEquals(targetIntent, fixture.switches.last().intent)
            } finally {
                settings.close()
            }
        }
    }
}

private fun testBackendSettings(): BackendSettings = BackendSettings(
    shell = Shell(ShellType.Sh, Path("/bin/sh")),
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

private class ExecutionFixture {
    val renamedTo = mutableListOf<String>()
    val forkedAt = mutableListOf<Pair<Int, Long>>()
    val revertedAt = mutableListOf<Pair<Int, Long>>()
    val switches = mutableListOf<TurnControlRequests.SwitchLlm>()
    val head = MutableStateFlow(TimelineHead(RevertClock(1L), 1))
    val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    val controls = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    val turnErrors = MutableSharedFlow<TurnError>(extraBufferCapacity = 16)
    var rejectImmediately = false

    suspend fun emitError(error: TurnError) {
        turnErrors.emit(error)
    }

    suspend fun rejectLatest() {
        val last = switches.last()
        controls.value = ControlsSnapshot(controls.value.version + 1, emptyList())
        turnErrors.emit(TurnError(last.commandId, "switchLlm", "AgentBusy", "Busy"))
    }
}

private suspend fun withExecutionFixture(
    runner: AgentRunnerSettings,
    run: suspend CoroutineScope.(KodexApplication, RpcAgentViewModel, ExecutionFixture) -> Unit,
) {
    val agentId = AgentId(42)
    val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    val settings = KodexAgentSettings(name = "Session", cwd = AgentCwd("desktop", "/workspace"), runner = runner)
    val allCommits = listOf(
        IndexedAgentCommit(0, settings, ts),
        IndexedAgentCommit(1, StableUserMessage(listOf(ContentItem.InputText("hello acp"))), ts),
    )
    val profile = AcpClientConfig(
        id = "test-client", name = "Test client", environmentId = "desktop", environmentName = "desktop",
        command = "fixture-acp", defaults = emptyMap(), online = true,
        updatedAt = Instant.fromEpochMilliseconds(0),
    )
    val fixture = ExecutionFixture()
    val client = object : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = when (route.id) {
            Global.getFrontendSettings.id -> CliFrontendSettings()
            Global.getSettings.id -> testBackendSettings()
            Global.listProviders.id, Global.getProviderCatalogs.id, Global.getMcpServers.id, Global.getEnvironments.id -> emptyList<Nothing>()
            Global.listEnvironmentTerminals.id -> emptyList<Nothing>()
            Global.listDirectories.id -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
            Global.listSessionGroupHeads.id -> emptyList<Nothing>()
            Global.listTaskSessions.id -> UnifiedTasksSnapshot(emptyList())
            Global.listAcpClientConfigs.id -> listOf(profile)
            Global.unarchiveSession.id -> Unit
            Stateless.stateAt.id -> AgentStateSnapshot.AssistantFinal
            Agent.getWorkspace.id -> AgentCwd("desktop", "/workspace")
            Agent.getAcpConfigOptions.id -> emptyList<Nothing>()
            Stateless.switchLlm.id -> {
                val req = body as TurnControlRequests.SwitchLlm
                fixture.switches += req
                val command = TurnControl.ReconfigureExecution(req.commandId, req.targetEpoch, req.intent)
                if (fixture.rejectImmediately) {
                    fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 2, emptyList())
                    fixture.turnErrors.tryEmit(TurnError(req.commandId, "switchLlm", "AgentBusy", "Busy"))
                } else {
                    fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 1, listOf(command))
                }
                TurnControlAccepted(req.commandId)
            }
            Stateless.revertTo.id -> {
                val req = body as TurnControlRequests.RevertTo
                fixture.revertedAt += req.untilExclusive to req.targetEpoch.value
                fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 2, emptyList())
                fixture.head.value = TimelineHead(RevertClock(fixture.head.value.revertClock.value + 1), req.untilExclusive - 1)
                TurnControlAccepted(req.commandId)
            }
            Agent.countCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryCount
                allCommits.count { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
            }
            Agent.getFirstCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                allCommits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .take(req.limit)
            }
            Agent.getLastCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                allCommits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .takeLast(req.limit)
            }
            Agent.summarizeWorkIntervals.id -> emptyList<WorkIntervalSummary>()
            Global.forkAgentHistory.id -> {
                val req = body as BusinessRequests.HistoryBoundary
                fixture.forkedAt += req.untilExclusive to req.expectedCacheNonce
                AgentId(99)
            }
            Agent.renameSession.id -> {
                val req = body as BusinessRequests.RenameSession
                fixture.renamedTo += req.name
                Unit
            }
            Agent.compareAndSetSettings.id -> error("Manual rename must never use compareAndSetSettings")
            else -> error("Unexpected call ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
            when (route) {
                Stateless.headChanges -> emitAll(fixture.head as Flow<R>)
                Stateless.turnState -> emitAll(fixture.turnState as Flow<R>)
                Stateless.controlsSnapshot -> emitAll(fixture.controls as Flow<R>)
                Stateless.turnErrors -> emitAll(fixture.turnErrors as Flow<R>)
                Agent.getAcpConfigOptionsFlow -> emit(emptyList<Nothing>() as R)
                Global.listEnvironmentTerminalsFlow -> emit(emptyList<Nothing>() as R)
                else -> {}
            }
            awaitCancellation()
        }

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
            error("Unexpected output request")
    }

    withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
        val session = app.viewModel.openSession(agentId)
        run(app, assertIs<RpcAgentViewModel>(session.rootAgent.value), fixture)
    }
}
