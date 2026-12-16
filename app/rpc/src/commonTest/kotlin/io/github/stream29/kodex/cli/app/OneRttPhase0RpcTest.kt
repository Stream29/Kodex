@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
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
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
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
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val envRecent = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-recent"),
            displayName = "Recent Host",
            osPlatform = OsPlatform.Macos,
            hostname = "recent.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val settingsEntered = CompletableDeferred<Unit>()
        val settingsRelease = CompletableDeferred<Unit>()
        val g84Entered = CompletableDeferred<Unit>()
        val catalogNonces = MutableSharedFlow<Long>(replay = 1, extraBufferCapacity = 8)
        catalogNonces.tryEmit(1L)

        var g84Calls = 0
        var g43Calls = 0
        val renamedCalls = mutableListOf<Pair<AgentId, String>>()
        val groupHeads = listOf(
            UnifiedSessionGroupSummary(
                environmentId = "env-old",
                cwd = "/old",
                partitions = mapOf(
                    SessionLifecycleKind.Active to UnifiedSessionGroupPartition(false, false, tOld),
                ),
            ),
            UnifiedSessionGroupSummary(
                environmentId = "env-recent",
                cwd = "/recent",
                partitions = mapOf(
                    SessionLifecycleKind.Active to UnifiedSessionGroupPartition(false, false, tRecent),
                ),
            ),
        )
        val rootId = AgentId(7)

        val http = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R = when (route) {
                G.listAcpClientConfigs -> emptyList<Nothing>()
                G.listSessionGroupHeads -> {
                    g84Calls++
                    g84Entered.complete(Unit)
                    groupHeads
                }
                G.listUnifiedSessionsInGroup -> {
                    val query = body as UnifiedSessionGroupQuery
                    val entries = if (query.environmentId == "env-recent" && query.cwd == "/recent") {
                        listOf(
                            UnifiedSessionEntry(
                                rootAgentId = rootId,
                                name = "Recent Session",
                                cwd = "/recent",
                                environmentId = "env-recent",
                                lifecycle = SessionLifecycle.Active,
                                running = false,
                                hasPendingAsk = false,
                                awaitingEvent = false,
                                hasError = false,
                                environmentOnline = true,
                                createdAt = tRecent,
                                updatedAt = tRecent,
                            ),
                        )
                    } else emptyList()
                    UnifiedSessionGroupPage(query.environmentId, entries, hiddenCount = 0)
                }
                G.isRootAgent -> {
                    g43Calls++
                    true
                }
                G.validateDirectory -> DirectoryValidationResult.Directory((body as DirectoryQuery).path)
                G.reportFrontendError -> FrontendErrorAdmission.Admitted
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
            override suspend fun followText(
                start: BusinessParameters.Output,
                isCurrent: () -> Boolean,
                apply: (UInt, String) -> Unit,
            ) = error("Unused")
        }

        val startup = async {
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/recent") { app ->
                // 1. recentEnvironment was derived from the concurrent startup G84 result.
                assertEquals("env-recent", app.viewModel.newSession.environmentId.value)
                assertEquals(1, g84Calls)

                // 2. First catalog mount reuses the startup G84 result with 0 duplicate G84 calls.
                val catalog = assertNotNull(app.viewModel.sessionCatalog)
                val observer = launch { catalog.observeGroups(flowOf(null)) { throw it } }
                try {
                    catalog.state.first { it.groups != null && it.pages.isNotEmpty() }
                    assertEquals(1, g84Calls, "First catalog sync must reuse startup G84 result without re-fetching")

                    // 3. Subsequent G87 invalidation invalidates the seed and performs a fresh G84 read.
                    catalogNonces.emit(2L)
                    runCurrent()
                    assertEquals(2, g84Calls, "Subsequent G87 frame must fetch fresh G84")

                    // 4. Catalog rename opens popup and confirms via A.renameSession with 0 G43 probes.
                    catalog.rename(rootId)
                    val renamePopup = assertIs<ApplicationPopupState.RenameSession>(app.viewModel.popup.value)
                    renamePopup.viewModel.updateDraftName("Renamed Session")
                    renamePopup.viewModel.rename()
                    assertEquals(listOf(rootId to "Renamed Session"), renamedCalls)
                    assertEquals(0, g43Calls, "Catalog rename must not issue G43 isRootAgent probe")
                } finally {
                    observer.cancel()
                }
            }
        }

        // G84 starts concurrently before the first settings snapshot.
        runCurrent()
        assertTrue(settingsEntered.isCompleted, "Settings startup read must have started")
        assertTrue(g84Entered.isCompleted, "G84 must start concurrently with RpcGlobalSettings.open")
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
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val nonces = MutableSharedFlow<Long>(replay = 1, extraBufferCapacity = 8)
        nonces.tryEmit(1L)
        var g84Calls = 0
        val http = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R = when (route) {
                G.listAcpClientConfigs -> emptyList<Nothing>()
                G.listSessionGroupHeads -> {
                    g84Calls++
                    emptyList<UnifiedSessionGroupSummary>()
                }
                G.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                G.validateDirectory -> DirectoryValidationResult.Directory((body as DirectoryQuery).path)
                G.reportFrontendError -> FrontendErrorAdmission.Admitted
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
            override suspend fun followText(
                start: BusinessParameters.Output,
                isCurrent: () -> Boolean,
                apply: (UInt, String) -> Unit,
            ) = error("Unused")
        }

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/repo") { app ->
            assertEquals(1, g84Calls)
            val catalog = assertNotNull(app.viewModel.sessionCatalog)
            val tasks = assertNotNull(app.viewModel.tasksCatalog)
            // Keep G87 active via Tasks, then emit a second nonce before Sessions ever mounts.
            val observeTasks = launch { tasks.observeTasks { throw it } }
            try {
                runCurrent()
                nonces.emit(2L)
                runCurrent()
                // Now Sessions mounts after invalidation: startup seed must have been cleared -> calls fresh G84.
                val observeSessions = launch { catalog.observeGroups(flowOf(null)) { throw it } }
                try {
                    catalog.state.first { it.groups != null }
                    assertEquals(2, g84Calls, "A second G87 frame before first Sessions read must discard startup G84 seed")
                } finally {
                    observeSessions.cancel()
                }
            } finally {
                observeTasks.cancel()
            }
        }
    }
}
