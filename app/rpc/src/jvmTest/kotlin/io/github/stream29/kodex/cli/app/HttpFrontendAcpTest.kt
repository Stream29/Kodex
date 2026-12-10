package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDialog
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.rpc.RpcAgentViewModel
import io.github.stream29.kodex.cli.rpc.RpcSessionSettingsSource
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
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
                Global.getSettings -> defaultBackendSettings()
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

    test("ACP runner sessions enable canRevertAndFork on history views, allow revert/fork, and rename via renameSession") {
        withExecutionFixture(AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client"))) { agent, fixture ->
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
        }
    }

    test("bound ACP config projects only live observations separately and writes a typed option with pending feedback") {
        val known = AcpConfigOption("model", "Model", "model", currentValue = "last-model")
        val runner = AgentRunnerSettings.Acp(
            AgentProviderConfig.Acp("test-client"),
            lastKnownConfigOptions = listOf(known),
        )
        withExecutionFixture(runner) { agent, fixture ->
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
                val runtimeChange = async { runtime.select(RuntimeMenuSelection.AcpOption("model", "new-model")) }
                val pending = runtime.state.first { it.executionConfigurationQueued }
                assertNotNull(pending.pendingConfigurationLabel)
                settings.state.first { (it as? SessionSettingsDataState.Available)?.snapshot?.executionConfigurationQueued == true }
                assertFalse(runtimeChange.isCompleted)
                assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("model", "new-model"), fixture.commands.single().intent)
                fixture.settle()
                assertEquals(fixture.rejection, assertIs<RuntimeConfigurationResult.Rejected>(runtimeChange.await()).rejection)

                fixture.settleImmediately = true
                val stale = assertIs<ReconfigureAgentExecutionResult.Rejected>(
                    settings.tryUpdateAcpConfigOption(snapshot.revision + 1, "model", "stale"),
                )
                assertEquals(ReconfigureAgentExecutionRejection.BaselineMismatch, stale.reason)
                assertEquals(1, fixture.commands.size)
                assertEquals(fixture.rejection, settings.tryUpdateAcpConfigOption(snapshot.revision, "model", "settings-model"))
                assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("model", "settings-model"), fixture.commands.last().intent)
                assertEquals(1L, fixture.commands.last().targetEpoch)
                current = false
                assertEquals(
                    ReconfigureAgentExecutionRejection.BaselineMismatch,
                    assertIs<ReconfigureAgentExecutionResult.Rejected>(
                        settings.tryUpdateAcpConfigOption(snapshot.revision, "model", "closed"),
                    ).reason,
                )
                assertEquals(2, fixture.commands.size)
            } finally {
                settings.close()
            }
        }
    }

    test("runtime uses patches for same-model effort and tier edits but Targets for explicit switches") {
        val provider = AgentProviderConfig.Responses("provider", OpenAiModelId("current"), ReasoningEffort.High)
        val runner = AgentRunnerSettings.Responses(
            provider, reasoningSummary = ReasoningSummary.Detailed, reasoningContext = ReasoningContext.AllTurns,
        )
        withExecutionFixture(runner) { agent, fixture ->
            fixture.settleImmediately = true
            val runtime = agent.runtimeConfiguration
            runtime.updateModelConfiguration(null, provider.model, ReasoningEffort.XHigh, ServiceTier.Default)
            runtime.updateModelConfiguration(provider.providerId, provider.model, provider.reasoningEffort, ServiceTier.Fast)
            assertEquals(
                listOf(
                    ExecutionConfigurationIntent.Patch.ReasoningOptions(runner.reasoning.copy(effort = ReasoningEffort.XHigh)),
                    ExecutionConfigurationIntent.Patch.Tier(ServiceTier.Fast),
                ),
                fixture.commands.map { it.intent },
            )
            val otherModel = OpenAiModelId("other")
            runtime.updateModelConfiguration(provider.providerId, otherModel, provider.reasoningEffort, ServiceTier.Default)
            runtime.updateModelConfiguration("other-provider", provider.model, provider.reasoningEffort, ServiceTier.Default)
            assertEquals(
                listOf(provider.copy(model = otherModel), provider.copy(providerId = "other-provider")),
                fixture.targets.map { it.targetProviderConfig },
            )

            val settings = RpcSessionSettingsSource(agent, this, { true }, canRenameSession = true)
            try {
                val snapshot = assertIs<SessionSettingsDataState.Available>(settings.state.value).snapshot
                settings.tryReconfigureExecution(
                    snapshot.revision, ReconfigureAgentExecutionRequest(targetCwd = snapshot.settings.cwd, targetProviderConfig = provider.copy(model = otherModel)),
                )
                assertEquals(ExecutionConfigurationIntent.Patch.Model(otherModel), fixture.commands.last().intent)
                val otherCwd = snapshot.settings.cwd.copy(path = "/another-workspace")
                settings.tryReconfigureExecution(
                    snapshot.revision, ReconfigureAgentExecutionRequest(targetCwd = otherCwd, targetProviderConfig = provider.copy(serviceTier = ServiceTier.Fast)),
                )
                assertEquals(otherCwd, fixture.targets.last().targetCwd)
                assertEquals(3, fixture.commands.size)
            } finally {
                settings.close()
            }
        }
    }
}

private class ExecutionFixture {
    val renamedTo = mutableListOf<String>()
    val forkedAt = mutableListOf<Pair<Int, Long>>()
    val revertedAt = mutableListOf<Pair<Int, Long>>()
    val commands = mutableListOf<TurnControl.ReconfigureExecution>()
    val targets = mutableListOf<ReconfigureAgentExecutionRequest>()
    val controls = MutableStateFlow(ControlQueueSnapshot(emptyList()))
    val rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy, "Busy")
    val settlement = ControlResult.Rejected(ControlRejection.PreconditionFailed, "AgentBusy:Busy")
    var settleImmediately = false
    private var settledCommandId: String? = null

    fun settle() {
        settledCommandId = commands.single().commandId
        controls.value = ControlQueueSnapshot(emptyList())
    }

    fun result(commandId: String) = settlement.takeIf { commandId == settledCommandId }
}

private suspend fun withExecutionFixture(
    runner: AgentRunnerSettings,
    run: suspend CoroutineScope.(RpcAgentViewModel, ExecutionFixture) -> Unit,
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
            ): R = when (route) {
                Global.getFrontendSettings -> CliFrontendSettings()
                Global.getSettings -> defaultBackendSettings()
                Global.listProviders, Global.getProviderCatalogs, Global.getMcpServers, Global.getEnvironments -> emptyList<Nothing>()
                Global.listEnvironmentTerminals -> emptyList<Nothing>()
                Global.listDirectories -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
                Global.listSessionGroupHeads -> emptyList<Nothing>()
                Global.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                Global.listAcpClientConfigs -> listOf(profile)
                Global.unarchiveSession -> Unit
                Agent.keepAgentAlive -> Unit
                Agent.getCacheNonce -> 1L
                Agent.getLatestIndex -> 1
                Agent.getRunningTurn -> false
                Agent.getState -> AgentStateSnapshot.AssistantMessage
                Agent.getWorkspace -> AgentCwd("desktop", "/workspace")
                Agent.getAcpConfigOptions -> emptyList<Nothing>()
                Agent.submitControl -> {
                    val submission = body as BusinessRequests.ControlSubmission
                    val command = assertIs<TurnControl.ReconfigureExecution>(submission.command)
                    fixture.commands += command
                    if (fixture.settleImmediately) {
                        ControlAdmission.AlreadySettled(fixture.settlement)
                    } else {
                        fixture.controls.value = ControlQueueSnapshot(listOf(command))
                        ControlAdmission.Accepted
                    }
                }
                Agent.getControlResult -> fixture.result((parameters as BusinessParameters.ControlResult).commandId)
                Agent.reconfigureAgentExecution -> {
                    fixture.targets += body as ReconfigureAgentExecutionRequest
                    fixture.rejection
                }
                Agent.countCommitsIn -> {
                    val req = body as BusinessRequests.HistoryCount
                    allCommits.count { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                }
                Agent.getFirstCommitsIn -> {
                    val req = body as BusinessRequests.HistoryPage
                    allCommits
                        .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                        .take(req.limit)
                }
                Agent.getLastCommitsIn -> {
                    val req = body as BusinessRequests.HistoryPage
                    allCommits
                        .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                        .takeLast(req.limit)
                }
                Agent.summarizeWorkIntervals -> emptyList<WorkIntervalSummary>()
                Global.forkAgentHistory -> {
                    val req = body as BusinessRequests.HistoryBoundary
                    fixture.forkedAt += req.untilExclusive to req.expectedCacheNonce
                    AgentId(99)
                }
                Agent.revertHistory -> {
                    val req = body as BusinessRequests.HistoryBoundary
                    fixture.revertedAt += req.untilExclusive to req.expectedCacheNonce
                    Unit
                }
                Agent.renameSession -> {
                    val req = body as BusinessRequests.RenameSession
                    fixture.renamedTo += req.name
                    Unit
                }
                Agent.compareAndSetSettings -> error("Manual rename must never use compareAndSetSettings")
                else -> error("Unexpected call ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
                when (route) {
                    Agent.getRunningTurnFlow -> emit(false as R)
                    Agent.getStateFlow -> emit(AgentStateSnapshot.AssistantMessage as R)
                    Agent.getLatestIndexFlow -> emit(1 as R)
                    Agent.getCacheNonceFlow -> emit(1L as R)
                    Agent.observeControls -> emitAll(fixture.controls as Flow<R>)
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
            run(assertIs<RpcAgentViewModel>(session.rootAgent.value), fixture)
        }
}
