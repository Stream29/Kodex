@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.project
import kotlinx.coroutines.test.advanceTimeBy
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class OneRttPhase0RpcTest {
    @Test
    fun startupIssuesG84ConcurrentlyWithSettingsReusesSeedInCatalogAndRenamesWithoutG43() = runTest {
        val tOld = Instant.parse("2026-12-01T00:00:00Z")
        val tRecent = Instant.parse("2026-12-10T00:00:00Z")
        val envOld = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-old"),
            displayName = "Old Host",
            osPlatform = OsPlatform.Linux,
            hostname = "old.local",
            status = EnvironmentStatus.Online,
        )
        val envRecent = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-recent"),
            displayName = "Recent Host",
            osPlatform = OsPlatform.Macos,
            hostname = "recent.local",
            status = EnvironmentStatus.Online,
        )
        val settingsEntered = CompletableDeferred<Unit>()
        val settingsRelease = CompletableDeferred<Unit>()
        val groupsEntered = CompletableDeferred<Unit>()
        val catalogNonces = MutableSharedFlow<Long>(replay = 1, extraBufferCapacity = 8)
        catalogNonces.tryEmit(1L)

        val reads = mutableListOf<CatalogReadQuery>()
        val renamedCalls = mutableListOf<Pair<AgentId, String>>()
        val rootId = AgentId(7)
        val recent = UnifiedSessionEntry(
            rootAgentId = rootId, name = "Recent Session", cwd = "/recent", environmentId = "env-recent",
            lifecycle = SessionLifecycle.Active, running = false, hasPendingAsk = false, awaitingEvent = false,
            hasError = false, environmentOnline = true, createdAt = tRecent, updatedAt = tRecent,
        )
        val entries = listOf(
            recent.copy(rootAgentId = AgentId(6), cwd = "/old", environmentId = "env-old", createdAt = tOld, updatedAt = tOld),
            recent,
        )

        val http = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R = when (route) {
                G.listAcpClientConfigs -> emptyList<Nothing>()
                G.readCatalog -> {
                    val query = body as CatalogReadQuery
                    reads += query
                    if (query == CatalogReadQuery.GroupsOnly) groupsEntered.complete(Unit)
                    query.project(entries)
                }
                G.validateDirectory -> DirectoryValidationResult.Directory((body as DirectoryQuery).path)
                G.reportFrontendError -> Unit
                A.renameSession -> {
                    val agentParam = parameters as BusinessParameters.Agent
                    val renameBody = body as BusinessRequests.RenameSession
                    renamedCalls += agentParam.agentId to renameBody.name
                    Unit
                }
                else -> error("Unexpected unary route: ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
            ): Flow<R> = when (route) {
                G.unifiedSessionCatalogNonce -> catalogNonces as Flow<R>
                G.getFrontendSettingsFlow -> flow { emit(CliFrontendSettings() as R); awaitCancellation() }
                G.getSettingsFlow -> flow {
                    settingsEntered.complete(Unit)
                    settingsRelease.await()
                    emit(BackendSettings(
                        contextSources = AgentContextSourceSettings(),
                        newSession = KodexNewSessionSettings(),
                        sessionTitle = SessionTitleSettings(),
                        mcpServers = emptyMap(),
                    ) as R)
                    awaitCancellation()
                }
                G.getProvidersFlow, G.getProviderCatalogsFlow, G.getMcpServersFlow ->
                    flow { emit(emptyList<Nothing>() as R); awaitCancellation() }
                G.getEnvironmentsFlow -> flow { emit(listOf(envOld, envRecent) as R); awaitCancellation() }
                else -> flow { awaitCancellation() }
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        }

        val startup = async {
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/recent") { app ->
                assertEquals("env-recent", app.viewModel.newSession.environmentId.value)
                assertEquals(CatalogReadQuery.GroupsOnly, reads.single())

                // The first page needs a complete view even when startup already has the groups.
                val catalog = assertNotNull(app.viewModel.sessionCatalog)
                val observer = launch { catalog.observeGroups(flowOf(null)) { throw it } }
                try {
                    catalog.state.first { it.groups != null && it.pages.isNotEmpty() }
                    assertIs<CatalogReadQuery.View>(reads[1])
                    assertEquals(1, reads.count { it == CatalogReadQuery.GroupsOnly })
                    advanceTimeBy(300)
                    runCurrent()
                    val before = reads.size

                    catalogNonces.emit(2L)
                    advanceTimeBy(300)
                    runCurrent()
                    assertEquals(before + 1, reads.size)
                    assertIs<CatalogReadQuery.View>(reads.last())

                    // Unknown unary routes fail the fixture, including any separate root probe.
                    catalog.rename(rootId)
                    val renamePopup = assertIs<ApplicationPopupState.RenameSession>(app.viewModel.popup.value)
                    renamePopup.viewModel.updateDraftName("Renamed Session")
                    renamePopup.viewModel.rename()
                    assertEquals(listOf(rootId to "Renamed Session"), renamedCalls)
                } finally {
                    observer.cancel()
                }
            }
        }

        runCurrent()
        assertTrue(settingsEntered.isCompleted, "Settings startup read must have started")
        assertTrue(groupsEntered.isCompleted, "GroupsOnly must start concurrently with RpcGlobalSettings.open")
        settingsRelease.complete(Unit)
        startup.await()
    }

    @Test
    fun catalogDiscardsStartupG84SeedIfCatalogInvalidatesBeforeFirstGroupRead() = runTest {
        val env = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Host 1",
            osPlatform = OsPlatform.Linux,
            hostname = "host1.local",
            status = EnvironmentStatus.Online,
        )
        val nonces = MutableSharedFlow<Long>(replay = 1, extraBufferCapacity = 8)
        nonces.tryEmit(1L)
        val reads = mutableListOf<CatalogReadQuery>()
        val http = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R = when (route) {
                G.listAcpClientConfigs -> emptyList<Nothing>()
                G.readCatalog -> {
                    val query = body as CatalogReadQuery
                    reads += query
                    query.project(emptyList())
                }
                G.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                G.validateDirectory -> DirectoryValidationResult.Directory((body as DirectoryQuery).path)
                G.reportFrontendError -> Unit
                else -> error("Unexpected unary route: ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
            ): Flow<R> = when (route) {
                G.unifiedSessionCatalogNonce -> nonces as Flow<R>
                G.getFrontendSettingsFlow -> flow { emit(CliFrontendSettings() as R); awaitCancellation() }
                G.getSettingsFlow -> flow {
                    emit(BackendSettings(
                        contextSources = AgentContextSourceSettings(),
                        newSession = KodexNewSessionSettings(),
                        sessionTitle = SessionTitleSettings(),
                        mcpServers = emptyMap(),
                    ) as R)
                    awaitCancellation()
                }
                G.getProvidersFlow, G.getProviderCatalogsFlow, G.getMcpServersFlow ->
                    flow { emit(emptyList<Nothing>() as R); awaitCancellation() }
                G.getEnvironmentsFlow -> flow { emit(listOf(env) as R); awaitCancellation() }
                else -> flow { awaitCancellation() }
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        }

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/repo") { app ->
            assertEquals(CatalogReadQuery.GroupsOnly, reads.single())
            val catalog = assertNotNull(app.viewModel.sessionCatalog)
            val tasks = assertNotNull(app.viewModel.tasksCatalog)
            // Keep G87 active via Tasks, then emit a second nonce before Sessions ever mounts.
            val observeTasks = launch { tasks.observeTasks { throw it } }
            try {
                runCurrent()
                nonces.emit(2L)
                runCurrent()
                // A hot catalog subscription already covers the first Sessions read.
                val observeSessions = launch { catalog.observeGroups(flowOf(null)) { throw it } }
                try {
                    catalog.state.first { it.groups != null }
                    assertEquals(2, reads.size)
                    assertIs<CatalogReadQuery.View>(reads.last())
                } finally {
                    observeSessions.cancel()
                }
            } finally {
                observeTasks.cancel()
            }
        }
    }
}
