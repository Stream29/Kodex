package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDialog
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.openai.ContentItem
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
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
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
            child.openEditAcpClient(initial.id)
            val editing = assertIs<ProvidersSettingsDialog.EditAcpClient>(child.state.value.dialog)
            child.updateAcpClientDraft(editing.token) { it.copy(defaults = mapOf("model" to "updated")) }
            child.saveAcpClientDraft(editing.token)
            child.state.first { it.acpClients.singleOrNull()?.defaults?.get("model") == "updated" }
            assertEquals(mapOf("model" to "updated"), profile.defaults)
            assertTrue(root.dismissPopup(popup))
        }
    }

    test("ACP runner sessions disable canRevertAndFork on history views, reject revert/fork, and rename via renameSession") {
        val acpAgentId = AgentId(42)
        val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val acpSettings = KodexAgentSettings(
            name = "ACP Session",
            cwd = AgentCwd("desktop", "/workspace"),
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId = "test-client")),
        )
        val allCommits = listOf(
            IndexedAgentCommit(0, acpSettings, ts),
            IndexedAgentCommit(1, StableUserMessage(listOf(ContentItem.InputText("hello acp"))), ts),
        )
        val profile = AcpClientConfig(
            id = "test-client", name = "Test client", environmentId = "desktop", environmentName = "desktop",
            command = "fixture-acp", defaults = emptyMap(), online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val renamedTo = mutableListOf<String>()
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
                Agent.renameSession -> {
                    val req = body as BusinessRequests.RenameSession
                    renamedTo += req.name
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
                    Agent.observeControls -> emit(ControlQueueSnapshot(emptyList()) as R)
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
            val session = app.viewModel.openSession(acpAgentId)
            val agent = assertNotNull(session.rootAgent.value)
            assertFalse(agent.history.canRevertAndFork.value)
            assertFalse(agent.historyIndex.canRevertAndFork.value)
            assertFailsWith<IllegalStateException> { agent.requestHistoryRevert(1, 1L) }
            assertFailsWith<IllegalStateException> { agent.forkHistory(1, 1L) }
            assertFailsWith<IllegalStateException> { agent.revertHistory(1, 1L) }

            agent.rename("Renamed ACP")
            assertEquals(listOf("Renamed ACP"), renamedTo)
        }
    }
}
