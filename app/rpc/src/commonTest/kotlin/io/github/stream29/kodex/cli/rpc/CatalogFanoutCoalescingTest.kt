@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class CatalogFanoutCoalescingTest {
    // -------------------------------------------------------------------------
    // G102: RpcGlobalSettings environments -> ACP clients auto-refresh
    // -------------------------------------------------------------------------

    @Test
    fun g102ReadsOnceForEmptyInitialIgnoresHeartbeatsReorderAndRenameCoalescesBurstsAndStopsOnAuthOrClose() = runTest {
        val envFlow = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
        val authExpired = MutableStateFlow<String?>(null)
        val onlineWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var listCalls = 0
        var inFlight = 0
        var maxConcurrency = 0
        var cancelledLists = 0
        var nextGate: CompletableDeferred<List<AcpClientConfig>>? = null
        var nextFailure: Throwable? = null
        var currentClients = listOf(acpClient("c1", "First"))

        val http = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R = when (route) {
                G.listAcpClientConfigs -> {
                    listCalls++
                    inFlight++
                    if (inFlight > maxConcurrency) maxConcurrency = inFlight
                    try {
                        nextFailure?.let { failure ->
                            nextFailure = null
                            throw failure
                        }
                        val gate = nextGate
                        if (gate != null) {
                            nextGate = null
                            gate.await()
                        } else {
                            currentClients
                        }
                    } catch (cancelled: CancellationException) {
                        cancelledLists++
                        throw cancelled
                    } finally {
                        inFlight--
                    }
                }
                else -> error("Unexpected unary route: ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
            ): Flow<R> = when (route) {
                G.getEnvironmentsFlow -> envFlow as Flow<R>
                G.getFrontendSettingsFlow -> flow { emit(CliFrontendSettings() as R); awaitCancellation() }
                G.getSettingsFlow -> flow { emit(emptyBackendSettings() as R); awaitCancellation() }
                G.getProvidersFlow, G.getProviderCatalogsFlow, G.getMcpServersFlow ->
                    flow { emit(emptyList<Nothing>() as R); awaitCancellation() }
                else -> flow { awaitCancellation() }
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        }

        val rpc = httpGlobalBusiness(http)
        val notifications = RpcReconnectNotifications(
            authenticationExpired = authExpired,
            onAuthExpired = { authExpired.value = it.message ?: "expired" },
            onFailure = { _, _ -> },
            onlineWakeups = onlineWakeups,
        )
        val global = RpcGlobalSettings.open(rpc, backgroundScope, 120, notifications, acpRefreshJitter = { 1.0 })
        try {
            // 1. Empty initial environments still triggers exactly 1 initial G102 read.
            runCurrent()
            assertEquals(1, listCalls)
            assertEquals(listOf("c1"), global.acpClients.value.map { it.id })

            // 2. Adding environments triggers a read; heartbeats, reordering, and renames trigger ZERO incremental reads.
            val envA = envDescriptor("a", "Host A", EnvironmentStatus.Online, 1L, heartbeat = 100L)
            val envB = envDescriptor("b", "Host B", EnvironmentStatus.Online, 1L, heartbeat = 200L)
            envFlow.value = listOf(envA, envB)
            runCurrent()
            assertEquals(2, listCalls)

            // Repeated heartbeats, order swap, and display name / hostname changes.
            envFlow.value = listOf(
                envB.copy(lastHeartbeatEpochMillis = 300L, displayName = "Renamed B", hostname = "b2"),
                envA.copy(lastHeartbeatEpochMillis = 400L, displayName = "Renamed A", hostname = "a2"),
            )
            runCurrent()
            envFlow.value = listOf(
                envA.copy(lastHeartbeatEpochMillis = 500L),
                envB.copy(lastHeartbeatEpochMillis = 600L),
            )
            runCurrent()
            assertEquals(2, listCalls, "Heartbeats, reorders, and renames must not re-read G102")

            // 3. Status change, generation change, and removal each trigger a refresh; burst during in-flight coalesces to 1 trailing read.
            val gate1 = CompletableDeferred<List<AcpClientConfig>>()
            nextGate = gate1
            envFlow.value = listOf(envA.copy(status = EnvironmentStatus.Offline), envB)
            runCurrent()
            assertEquals(3, listCalls)
            assertEquals(1, inFlight)

            // Burst of real topology changes while gate1 is in flight -> no cancel, no overlap.
            envFlow.value = listOf(envA.copy(status = EnvironmentStatus.Online, connectionGeneration = ConnectionGeneration(2L)), envB)
            runCurrent()
            envFlow.value = listOf(envA.copy(status = EnvironmentStatus.Online, connectionGeneration = ConnectionGeneration(3L)))
            runCurrent()
            assertEquals(3, listCalls)
            assertEquals(1, maxConcurrency)
            assertEquals(0, cancelledLists)

            // Explicit local edit during in-flight read must NOT be overwritten by stale gate1 result.
            val savedDuringRead = acpClient("saved-edit", "Edited")
            global.applySavedAcpClient(savedDuringRead)

            val gate2 = CompletableDeferred<List<AcpClientConfig>>()
            nextGate = gate2
            gate1.complete(listOf(acpClient("stale", "Stale")))
            runCurrent()
            assertTrue(global.acpClients.value.any { it.id == "saved-edit" }, "Stale in-flight result must not overwrite explicit edit")
            assertEquals(4, listCalls, "Burst during in-flight read must coalesce to exactly one trailing read")

            gate2.complete(listOf(acpClient("latest", "Latest")))
            runCurrent()
            assertEquals(listOf("latest"), global.acpClients.value.map { it.id })

            // 4. Retryable read failure backs off and recovers via wakeup / virtual time.
            nextFailure = BusinessTransportUnavailable("temporary disconnect")
            currentClients = listOf(acpClient("after-backoff", "Recovered"))
            envFlow.value = listOf(envA.copy(connectionGeneration = ConnectionGeneration(4L)))
            runCurrent()
            assertEquals(5, listCalls)
            // Before 1s backoff elapses, no retry yet.
            advanceTimeBy(500.milliseconds)
            runCurrent()
            assertEquals(5, listCalls)
            // Online wakeup cuts backoff short immediately.
            onlineWakeups.emit(Unit)
            runCurrent()
            assertEquals(6, listCalls)
            assertEquals(listOf("after-backoff"), global.acpClients.value.map { it.id })

            // 5. Authentication expiry immediately cancels an in-flight read and blocks future reads and stale writes.
            val authGate = CompletableDeferred<List<AcpClientConfig>>()
            nextGate = authGate
            envFlow.value = listOf(envA.copy(connectionGeneration = ConnectionGeneration(5L)))
            runCurrent()
            assertEquals(7, listCalls)
            assertEquals(1, inFlight)

            authExpired.value = "401 expired"
            runCurrent()
            assertEquals(1, cancelledLists, "Auth expiry must interrupt suspended G102 read")
            assertEquals(0, inFlight)

            // Further topology changes after auth expiry produce zero reads.
            envFlow.value = listOf(envA.copy(connectionGeneration = ConnectionGeneration(6L)))
            advanceTimeBy(10_000.milliseconds)
            runCurrent()
            assertEquals(7, listCalls)
            assertEquals(listOf("after-backoff"), global.acpClients.value.map { it.id })
        } finally {
            global.close()
            global.join()
        }

        // 6. Owner close also cancels in-flight G102 reads and prevents any subsequent reads.
        val closeAuth = MutableStateFlow<String?>(null)
        val closeGate = CompletableDeferred<List<AcpClientConfig>>()
        nextGate = closeGate
        val second = RpcGlobalSettings.open(
            rpc,
            backgroundScope,
            120,
            RpcReconnectNotifications(authenticationExpired = closeAuth, onFailure = { _, _ -> }),
            acpRefreshJitter = { 1.0 },
        )
        runCurrent()
        val callsAtClose = listCalls
        val cancelsBeforeClose = cancelledLists
        second.close()
        second.join()
        runCurrent()
        assertEquals(cancelsBeforeClose + 1, cancelledLists)
        envFlow.value = listOf(envDescriptor("z", "Z", EnvironmentStatus.Online, 9L, heartbeat = 999L))
        advanceTimeBy(5_000.milliseconds)
        runCurrent()
        assertEquals(callsAtClose, listCalls)
    }

    // -------------------------------------------------------------------------
    // G121: Tab metadata activation gating, 300ms window, background rename, rebind, errors
    // -------------------------------------------------------------------------

    @Test
    fun g121TabsThrottleBackgroundReadsCoalesceAt300msFlushDirtyOnReturnForceRenameInBackgroundAndSurviveRebind() = runTest {
        val upstream = MutableSharedFlow<Long>(extraBufferCapacity = 16)
        var subscriptions = 0
        val catalogHttp = object : BusinessHttpClient by stubNoopHttpClient() {
            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
                check(route.id == G.unifiedSessionCatalogNonce.id)
                return upstream.onStart { subscriptions++ } as Flow<R>
            }
        }
        val catalogChanges = RpcCatalogReads(
            backgroundScope, httpGlobalBusiness(catalogHttp), MutableStateFlow(emptyList()),
        ).unifiedSessionCatalogNonce()
        val readLog = mutableListOf<AgentId>()
        val activeReadGates = mutableMapOf<AgentId, CompletableDeferred<TabLookup>>()
        val batch = CompletableDeferred<TabsSnapshot>()
        val batches = mutableListOf<List<AgentId>>()
        val opens = mutableListOf<AgentId>()
        val readErrors = mutableMapOf<AgentId, Throwable?>()
        val names = mutableMapOf(AgentId(1) to "Root 1", AgentId(2) to "Root 2", AgentId(3) to "Child 3")
        val renameHooks = mutableMapOf<AgentId, () -> Unit>()

        val stubClient = stubNoopHttpClient()
        val backend = object : SessionViewsBackend {
            override suspend fun archiveSession(rootAgentId: AgentId) = Unit
            override suspend fun unarchiveSession(rootAgentId: AgentId) = Unit
            override suspend fun reopenAgent(agentId: AgentId) = Unit
            override suspend fun readTabs(query: TabsQuery): TabsSnapshot {
                if (query.agentIds.size == 31) {
                    batches += query.agentIds
                    return batch.await()
                }
                val activeId = query.agentIds.first()
                val expected = if (activeId == AgentId(3)) listOf(activeId, AgentId(1)) else listOf(activeId)
                assertEquals(expected, query.agentIds)
                readLog += activeId
                return TabsSnapshot(query.agentIds.map { id ->
                    readErrors[id]?.let { throw it }
                    activeReadGates.remove(id)?.await() ?: names[id]?.let {
                        metadataSnapshot(id, it, isRoot = id != AgentId(3))
                    } ?: TabLookup.NotFound(id)
                })
            }

            override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = Unit
            override suspend fun deleteSession(rootAgentId: AgentId): Boolean = true
            override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult = error("Unused")
            override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = error("Unused")
            override suspend fun admitFirstSubmit(
                agentId: AgentId, request: TurnControlRequests.Submit,
            ): TurnControlAccepted = error("Unexpected first submission in a catalog read")
            override suspend fun openBinding(
                agentId: AgentId,
                scope: CoroutineScope,
                onSessionRenamed: () -> Unit,
                invalidate: (Throwable) -> Unit,
            ): RpcSessionBinding {
                renameHooks[agentId] = onSessionRenamed
                return createTestSessionBinding(
                    scope, metadataSnapshot(agentId, names.getValue(agentId), isRoot = agentId != AgentId(3)),
                    stubClient, onSessionRenamed, invalidate, opens,
                )
            }
        }

        val views = RpcSessionViews.createForTest(backgroundScope, backend, catalogChanges)
        try {
            runCurrent()
            // SupervisorJob owns cancellation but does not itself run a coroutine.
            fun Job.coroutines(): Int = children.sumOf { child ->
                child.coroutines() + if (child is CoroutineScope) 1 else 0
            }
            val owner = checkNotNull(backgroundScope.coroutineContext[Job])
            val coroutinesBefore = owner.coroutines()
            val tabs = (1..32).map { views.dormant(AgentId(it)) }
            runCurrent()
            assertEquals(coroutinesBefore, owner.coroutines())
            assertEquals(0, subscriptions)
            assertTrue(batches.isEmpty() && readLog.isEmpty() && opens.isEmpty())
            assertTrue(tabs.all { it.role.value == AgentTabRole.Resolving && it.agent.value == null })

            val root1 = views.openImmediate(AgentId(1))
            val root2 = views.dormant(AgentId(2))
            val child3 = views.dormant(AgentId(3))
            assertSame(tabs.first(), root1)
            val refresh = async { views.refreshDormant(tabs.drop(1)) }
            runCurrent()
            assertEquals(listOf(tabs.drop(1).map { it.agentId }), batches)
            assertEquals(listOf(AgentId(1)), opens)
            assertEquals(AgentTabRole.Root, root1.role.value)
            assertEquals(AgentTabRole.Resolving, root2.role.value)
            assertNull(child3.agent.value)
            assertTrue(readLog.isEmpty(), "A67.Open publishes the selected tab before either G87 or G121 returns")
            assertEquals(1, subscriptions)
            val sidebar = backgroundScope.launch { catalogChanges.collect {} }
            runCurrent()
            assertEquals(1, upstream.subscriptionCount.value)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertTrue(readLog.isEmpty(), "A67.Open must not queue a speculative G121 before G87 arrives")
            upstream.emit(1L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(listOf(AgentId(1)), readLog, "One calibration for a delayed first G87 frame")
            assertEquals(1, catalogChanges.replayCache.size)
            sidebar.cancelAndJoin()

            val closed = tabs[3]
            views.releaseAgent(closed)
            val replacement = views.dormant(closed.agentId)
            assertNotSame(closed, replacement)
            assertEquals(PersistedSessionLifecycleState.Closed, closed.lifecycle.value)

            // Global catalog burst while root1 is active: 299ms no read, 300ms exactly 1 read on root1 only!
            names[AgentId(1)] = "Root 1 v2"
            names[AgentId(2)] = "Root 2 v2"
            names[AgentId(3)] = "Child 3 v2"
            repeat(5) { upstream.emit(1L) } // Equal server nonces after reconnect are still live frames.
            runCurrent()
            assertEquals(listOf(AgentId(1)), readLog)

            advanceTimeBy(299.milliseconds)
            runCurrent()
            assertEquals(listOf(AgentId(1)), readLog)

            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(AgentId(1), AgentId(1)), readLog)
            assertEquals("Root 1 v2", root1.name.value)

            // First activation and concurrent open must share one binding on the original handle.
            root1.setActive(false)
            root2.setActive(true)
            root2.setActive(true)
            assertSame(root2, views.openImmediate(AgentId(2)))
            runCurrent()
            assertSame(root2, views.openAgent(AgentId(2)))
            assertEquals(listOf(AgentId(1), AgentId(2)), opens)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(listOf(AgentId(1), AgentId(1)), readLog, "A hot replay does not re-read the new tab")
            assertEquals(1, subscriptions)
            assertEquals("Root 2 v2", root2.name.value)

            // The late batch must neither remove the activated tab nor affect a reopened ID.
            val missing = tabs[4]
            batch.complete(TabsSnapshot(tabs.drop(1).map { tab ->
                when (tab) {
                    root2, closed, missing -> TabLookup.NotFound(tab.agentId)
                    child3 -> metadataSnapshot(tab.agentId, "Child 3", isRoot = false).copy(running = true)
                    else -> metadataSnapshot(tab.agentId, "Restored", isRoot = true)
                }
            }))
            assertSame(missing, refresh.await().single())
            assertEquals(AgentTabRole.Resolving, replacement.role.value)
            assertEquals(AgentTabRole.Root, tabs.last().role.value)
            assertEquals(AgentTabRole.Subagent(AgentId(1), AgentId(1)), child3.role.value)
            assertTrue(child3.running.value)
            assertNull(child3.agent.value)
            assertEquals(SessionViewStatus.Ready, root2.status.value)
            assertEquals("Root 2 v2", root2.name.value)

            // Switching to clean root1 (no catalogChanges happened while root1 was background) triggers ZERO reads.
            root2.setActive(false)
            root1.setActive(true)
            runCurrent()
            assertEquals(2, readLog.size, "Returning to a clean tab must not trigger a metadata read")

            // Switching away to No Selection (all background): catalog burst produces ZERO reads.
            root1.setActive(false)
            upstream.emit(100L)
            advanceTimeBy(1_000.milliseconds)
            runCurrent()
            assertEquals(2, readLog.size)

            // Explicit rename on background root1 forces immediate refresh on root1 ONLY (root2 & child3 unaffected).
            names[AgentId(1)] = "Root 1 Renamed In BG"
            assertNotNull(renameHooks[AgentId(1)]).invoke()
            runCurrent()
            assertEquals(List(3) { AgentId(1) }, readLog)
            assertEquals("Root 1 Renamed In BG", root1.name.value)

            // In-flight read is NOT cancelled when switching to background; rename arriving mid-read runs right after completion.
            root1.setActive(true)
            val inFlightGate = CompletableDeferred<TabLookup>()
            activeReadGates[AgentId(1)] = inFlightGate
            upstream.emit(101L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(4, readLog.size)
            root1.setActive(false) // Must NOT cancel inFlightGate!
            assertFalse(inFlightGate.isCancelled)
            names[AgentId(1)] = "Root 1 After InFlight Rename"
            assertNotNull(renameHooks[AgentId(1)]).invoke()
            runCurrent()
            assertEquals(4, readLog.size, "Rename must not preempt in-flight read")
            inFlightGate.complete(metadataSnapshot(AgentId(1), "Root 1 Mid", isRoot = true))
            runCurrent()
            assertEquals(5, readLog.size, "Rename during in-flight read must run immediately upon completion")
            assertEquals("Root 1 After InFlight Rename", root1.name.value)

            // Ordinary metadata failure retains last name and allows subsequent refresh to recover.
            root1.setActive(true)
            readErrors[AgentId(1)] = IllegalStateException("transient metadata read failure")
            upstream.emit(102L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(6, readLog.size)
            assertEquals("Root 1 After InFlight Rename", root1.name.value)
            readErrors.remove(AgentId(1))
            names[AgentId(1)] = "Root 1 Recovered"
            upstream.emit(103L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(7, readLog.size)
            assertEquals("Root 1 Recovered", root1.name.value)

            // Rebinding root1 preserves activeState (here set background before rebind) and never resurrects old tasks.
            root1.awaitReady()
            val previousBinding = root1.current()
            root1.setActive(false)
            val readsBeforeRebind = readLog.size
            names[AgentId(1)] = "Root 1 Rebound"
            previousBinding.failRecovery(BusinessTransportUnavailable("drop"))
            // Retry starts only after the old binding's children have finished shutting down.
            assertEquals(SessionViewStatus.Loading, root1.status.first { it != SessionViewStatus.Ready })
            assertEquals(SessionViewStatus.Ready, root1.status.first { it != SessionViewStatus.Loading })
            assertNotSame(previousBinding, root1.current())
            runCurrent()
            assertEquals(readsBeforeRebind, readLog.size, "Rebound background tab must preserve inactive state and not auto-read")
            assertEquals(listOf(AgentId(1), AgentId(2), AgentId(1)), opens)
            assertEquals("Root 1 Rebound", root1.name.value)
            root1.setActive(true)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(readsBeforeRebind, readLog.size, "Reopening already refreshed metadata via A67.Open")
            root1.setActive(false)
            upstream.emit(104L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(readsBeforeRebind, readLog.size)
            root1.setActive(true)
            runCurrent()
            assertEquals(listOf(AgentId(1)), readLog.drop(readsBeforeRebind))

            // An authoritative missing entry terminates the child, not its live parent.
            root1.setActive(false)
            child3.setActive(true)
            child3.awaitReady()
            runCurrent()
            assertFalse(child3.running.value)
            assertEquals(AgentTabRole.Subagent(AgentId(1), AgentId(1)), child3.role.value)
            names.remove(AgentId(3))
            upstream.emit(199L)
            assertEquals(SessionViewStatus.Missing, child3.status.first { it != SessionViewStatus.Ready })
            val childLifecycle = assertIs<PersistedSessionLifecycleState.Failed>(child3.lifecycle.value)
            assertFalse(childLifecycle.retryable)
            assertTrue(childLifecycle.notFound)
            assertEquals(SessionViewStatus.Ready, root1.status.value)
            val child3ReadsAfterNotFound = readLog.count { it == AgentId(3) }
            assertEquals(1, child3ReadsAfterNotFound)
            upstream.emit(200L)
            advanceTimeBy(5_000.milliseconds)
            runCurrent()
            assertEquals(child3ReadsAfterNotFound, readLog.count { it == AgentId(3) }, "Missing tab must not continue metadata reads")

            views.releaseAgent(child3)
            assertEquals(1, subscriptions)
            assertEquals(1, batches.size)
        } finally {
            views.shutdown()
        }
        advanceTimeBy(4_999.milliseconds)
        runCurrent()
        assertEquals(1, upstream.subscriptionCount.value)
        assertEquals(1, catalogChanges.replayCache.size)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(0, upstream.subscriptionCount.value)
        assertTrue(catalogChanges.replayCache.isEmpty())
    }

    @Test
    fun a67OpenPublishesBeforeStreamFramesAndOnlyWritesWaitForAllThree() = runTest {
        val runtime = SnapshotRuntime()
        val core = runtime.start(backgroundScope)
        val initial = async { core.awaitInitial() }
        runCurrent()
        assertTrue(initial.isCompleted)
        assertIs<InitialWindow.Latest>(assertIs<AgentSnapshotQuery.Open>(runtime.requests.single()).window)
        assertEquals(core.initialOpen, core.publishedCore.value)
        assertEquals(core.initialOpen.window, core.projection.initialWindow?.window)
        assertEquals(1, runtime.heads.subscriptionCount.value)
        assertEquals(1, runtime.turns.subscriptionCount.value)
        assertEquals(1, runtime.controls.subscriptionCount.value)
        assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)
        runtime.heads.emit(core.initialOpen.head)
        runCurrent()
        assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)
        runtime.turns.emit(TurnState.NotActive)
        runCurrent()
        assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)
        runtime.controls.emit(ControlsSnapshot(0L, emptyList()))
        advanceTimeBy(300.milliseconds)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, core.sync.value)
        assertEquals(1, runtime.requests.size)
    }

    @Test
    fun a67SameGenerationProgressPublishesImmediatelyAndCoalescesToOneTrailingCore() = runTest {
        val gate = CompletableDeferred<Unit>()
        val runtime = SnapshotRuntime { if (it == 1) gate.await() }
        val owner = Job(backgroundScope.coroutineContext[Job])
        val core = runtime.start(CoroutineScope(backgroundScope.coroutineContext + owner))
        try {
            runCurrent()
            runtime.turns.emit(TurnState.NotActive)
            runtime.controls.emit(ControlsSnapshot(0L, emptyList()))
            for (index in 1..4) {
                runtime.heads.emit(TimelineHead(RevertClock(1L), index))
                advanceTimeBy(150.milliseconds)
            }
            assertIs<AgentSnapshotQuery.Open>(runtime.requests.single())
            gate.complete(Unit)
            runCurrent()
            assertEquals(0, core.publishedCore.value?.head?.headIndex)
            assertEquals(AgentCoreSyncState.Ready, core.sync.value)
            val latest = TimelineHead(RevertClock(1L), 4)
            assertEquals(latest, core.projection.currentHead())
            advanceTimeBy(119.milliseconds)
            runCurrent()
            assertEquals(1, runtime.requests.size)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(AgentSnapshotQuery.Core(latest), runtime.requests.drop(1).single())
            assertEquals(latest, core.publishedCore.value?.head)
            runtime.heads.emit(latest)
            advanceTimeBy(200.milliseconds)
            runCurrent()
            assertEquals(2, runtime.requests.size)
        } finally {
            owner.cancelAndJoin()
        }
        assertEquals(0, runtime.heads.subscriptionCount.value)
    }

    @Test
    fun derivedThreeMismatchTypesShareOneImmediateRetryBudgetWithoutBusyLoopAndOtherErrorsRecover() = runTest {
        val mismatchCases: List<Pair<String, Throwable>> = listOf(
            "RevertClockMismatchException" to RevertClockMismatchException(RevertClock(1L), RevertClock(2L)),
            "CacheNonceMismatch" to CacheNonceMismatch(),
            "BusinessCallException(REVERT_CLOCK_MISMATCH)" to BusinessCallException(
                BusinessCallFailure.Reported(
                    BusinessError(BusinessErrorCode.REVERT_CLOCK_MISMATCH, "req-mismatch", BusinessEffect.NotApplied),
                ),
                A.snapshot.id,
            ),
        )

        for ((label, mismatchError) in mismatchCases) {
            val runtime = SnapshotRuntime { if (it == 1) throw mismatchError }
            val owner = Job(backgroundScope.coroutineContext[Job])
            val core = runtime.start(CoroutineScope(backgroundScope.coroutineContext + owner))
            try {
                runCurrent()
                assertEquals(2, runtime.requests.size, "Expected one immediate A67 retry for $label")
                assertEquals(core.initialOpen, core.publishedCore.value)
            } finally {
                owner.cancelAndJoin()
            }
        }

        val runtime = SnapshotRuntime { attempt ->
            when (attempt) {
                1 -> throw mismatchCases.last().second
                2 -> throw CacheNonceMismatch()
                3 -> throw BusinessTransportUnavailable("snapshot disconnected")
            }
        }
        val core = runtime.start(backgroundScope)
        runCurrent()
        assertEquals(2, runtime.requests.size)
        assertNull(core.publishedCore.value)
        advanceTimeBy(10_000.milliseconds)
        runCurrent()
        assertEquals(4, runtime.requests.size, "Retry across rounds without waiting for another head")
        assertEquals(core.initialOpen, core.publishedCore.value)
    }

    @Test
    fun secondCoreMismatchWithANewerHeadUsesTheTrailingSlot() = runTest {
        val gate = CompletableDeferred<Unit>()
        val runtime = SnapshotRuntime { attempt ->
            when (attempt) {
                2 -> throw RevertClockMismatchException(RevertClock(1L), RevertClock(2L))
                3 -> {
                    gate.await()
                    throw CacheNonceMismatch()
                }
            }
        }
        val core = runtime.start(backgroundScope)
        runCurrent()
        runtime.heads.emit(TimelineHead(RevertClock(1L), 1))
        advanceTimeBy(120.milliseconds)
        runCurrent()
        assertEquals(3, runtime.requests.size)
        val next = TimelineHead(RevertClock(2L), 1)
        runtime.heads.emit(next)
        runCurrent()
        gate.complete(Unit)
        advanceTimeBy(119.milliseconds)
        runCurrent()
        assertEquals(3, runtime.requests.size)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(AgentSnapshotQuery.Core(next), runtime.requests.drop(3).single())
        assertEquals(next, core.publishedCore.value?.head)
    }
}

private fun acpClient(id: String, name: String) = AcpClientConfig(
    id = id,
    name = name,
    environmentId = "a",
    environmentName = "Host A",
    command = "acp",
    online = true,
    updatedAt = Instant.fromEpochMilliseconds(0),
)

private fun envDescriptor(
    id: String,
    name: String,
    status: EnvironmentStatus,
    generation: Long?,
    heartbeat: Long?,
) = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = name,
    osPlatform = OsPlatform.Linux,
    hostname = id,
    status = status,
    connectionGeneration = generation?.let(::ConnectionGeneration),
    lastHeartbeatEpochMillis = heartbeat,
)

private fun emptyBackendSettings() = BackendSettings(
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

private fun testAgentSettings(name: String) = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    name = name,
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p", OpenAiModelId("m"))),
)

private fun metadataSnapshot(agentId: AgentId, name: String, isRoot: Boolean): TabLookup.Found =
    TabLookup.Found(
        agentId = agentId,
        parentAgentId = if (isRoot) null else AgentId(1),
        rootAgentId = if (isRoot) agentId else AgentId(1),
        name = name,
        cwd = AgentCwd("env-1", "/repo"),
        lifecycle = if (isRoot) SessionLifecycle.Active else null,
        state = AgentStateValue.Empty,
    )

internal fun stubNoopHttpClient(): BusinessHttpClient = object : BusinessHttpClient {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
        mayRetry: () -> Boolean,
    ): R = error("Unexpected unary call ${route.id}")

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        flow { awaitCancellation() }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
}

private suspend fun createTestSessionBinding(
    scope: CoroutineScope,
    tab: TabLookup.Found,
    client: BusinessHttpClient,
    onSessionRenamed: () -> Unit,
    invalidate: (Throwable) -> Unit,
    opens: MutableList<AgentId>,
): RpcSessionBinding {
    val agentId = tab.agentId
    val head = TimelineHead(RevertClock(1L), 0)
    val bindingClient = object : BusinessHttpClient by client {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>,
            parameters: P,
            body: B,
            mayRetry: () -> Boolean,
        ): R = when (route.id) {
            A.snapshot.id -> {
                opens += agentId
                val settings = testAgentSettings(checkNotNull(tab.name))
                RpcProjectionFixture(agentId, head, listOf(IndexedAgentCommit(0, settings, Instant.DISTANT_PAST)), tab = tab)
                    .snapshot(assertIs<AgentSnapshotQuery.Open>(body))
            }
            else -> error("Unexpected unary ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
            when (route.id) {
                S.headChanges.id -> emit(head as R)
                S.turnState.id -> emit(TurnState.NotActive as R)
                S.controlsSnapshot.id -> emit(ControlsSnapshot(0L, emptyList()) as R)
                G.listEnvironmentTerminalsFlow.id -> emit(emptyList<Nothing>() as R)
            }
            awaitCancellation()
        }
    }
    return RpcSessionBinding.createFromHttp(
        global = httpGlobalBusiness(bindingClient),
        runtime = httpAgentBusiness(bindingClient),
        client = bindingClient,
        scope = scope,
        agentId = agentId,
        invalidate = invalidate,
        onSessionRenamed = onSessionRenamed,
    )
}

private class SnapshotRuntime(
    private val beforeSnapshot: suspend (Int) -> Unit = {},
) : AgentBusiness by httpAgentBusiness(stubNoopHttpClient()) {
    val heads = MutableSharedFlow<TimelineHead>()
    val turns = MutableSharedFlow<TurnState>()
    val controls = MutableSharedFlow<ControlsSnapshot>()
    val requests = mutableListOf<AgentSnapshotQuery>()

    fun start(scope: CoroutineScope) = BuiltInSessionCore(
        page = scope, agentId = AgentId(7), client = stubNoopHttpClient(),
        invalidate = { throw it }, jitter = { 1.0 }, runtime = this,
    )

    override suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult {
        requests += query
        beforeSnapshot(requests.size)
        val head = (query as? AgentSnapshotQuery.Core)?.atHead ?: TimelineHead(RevertClock(1L), 0)
        val settings = testAgentSettings("head-${head.revertClock.value}-${head.headIndex}")
        return RpcProjectionFixture(agentId, head, listOf(IndexedAgentCommit(0, settings, Instant.DISTANT_PAST)))
            .snapshot(query)
    }

    override fun observeHead(agentId: AgentId) = heads
    override fun observeTurnState(agentId: AgentId) = turns
    override fun observeControlsSnapshot(agentId: AgentId) = controls
}
