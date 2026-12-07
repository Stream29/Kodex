package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.acp.AcpClientDialog
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as Acp
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val httpFrontendAcpTest by testSuite {
    test("the HTTP application binds the unified catalogs and workspace options, with ACP Settings independent") {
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
                Global.getAuthentication -> SettingsAuthenticationState.Authenticated()
                Global.getAccountUsage -> SettingsAccountUsageState.Unavailable
                Global.getModels, Global.listOpenAiCredentials, Global.getMcpServers, Global.getEnvironments -> emptyList<Nothing>()
                Global.listDirectories -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
                Global.listSessionGroupHeads -> emptyList<Nothing>()
                Global.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                Acp.listClientConfigs -> listOf(profile)
                Acp.upsertClientConfig -> {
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
                val targets = root.newSession.workspaceTargets.first { it.isNotEmpty() }
                assertEquals(WorkspaceTarget.AcpClient(profile.id, profile.environmentId), targets.single().target)
                assertEquals(false, targets.single().online)
            } finally {
                observeSessions.cancelAndJoin()
                observeTasks.cancelAndJoin()
            }
            assertEquals(listOf("catalog changes"), requests)

            val popup = root.openSettingsPopup(null, SettingsPage.Acp)
            val child = assertNotNull(popup.viewModel.acp)
            val initial = child.state.first { !it.loading }.clients.single()
            assertEquals(profile, initial)
            child.details(initial.id)
            child.edit(assertIs<AcpClientDialog.Details>(child.state.value.dialog).token)
            val draft = assertIs<AcpClientDialog.Editing>(child.state.value.dialog)
            child.updateDraft(draft.token, draft.name, draft.environmentId, draft.command, draft.argsText, mapOf("model" to "updated"))
            child.save(draft.token)
            child.state.first { it.clients.singleOrNull()?.defaults?.get("model") == "updated" }
            assertEquals(mapOf("model" to "updated"), profile.defaults)
            assertTrue(root.dismissPopup(popup))
        }
    }
}
