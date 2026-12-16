@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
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
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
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
        val catalogChanges = MutableSharedFlow<Long>(extraBufferCapacity = 16)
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
                if (query.agentIds.size > 1 && !batch.isCompleted) {
                    batches += query.agentIds
                    return batch.await()
                }
                readLog += query.agentIds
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
            override suspend fun openBinding(
                agentId: AgentId,
                scope: CoroutineScope,
                onSessionRenamed: () -> Unit,
                invalidate: (Throwable) -> Unit,
            ): RpcSessionBinding {
                opens += agentId
                renameHooks[agentId] = onSessionRenamed
                return createTestSessionBinding(scope, agentId, stubClient, onSessionRenamed, invalidate)
            }
        }

        val views = RpcSessionViews.createForTest(backgroundScope, backend, catalogChanges)
        try {
            // SupervisorJob owns cancellation but does not itself run a coroutine.
            fun Job.coroutines(): Int = children.sumOf { child ->
                child.coroutines() + if (child is CoroutineScope) 1 else 0
            }
            val owner = checkNotNull(backgroundScope.coroutineContext[Job])
            val coroutinesBefore = owner.coroutines()
            val tabs = (1..32).map { views.dormant(AgentId(it)) }
            runCurrent()
            assertEquals(coroutinesBefore, owner.coroutines())
            assertEquals(0, catalogChanges.subscriptionCount.value)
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
            assertEquals(listOf(AgentId(1)), readLog)

            val closed = tabs[3]
            views.releaseAgent(closed)
            val replacement = views.dormant(closed.agentId)
            assertNotSame(closed, replacement)
            assertEquals(PersistedSessionLifecycleState.Closed, closed.lifecycle.value)

            // Global catalog burst while root1 is active: 299ms no read, 300ms exactly 1 read on root1 only!
            names[AgentId(1)] = "Root 1 v2"
            names[AgentId(2)] = "Root 2 v2"
            names[AgentId(3)] = "Child 3 v2"
            repeat(5) { catalogChanges.emit(it.toLong() + 1L) }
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
            assertEquals(listOf(AgentId(1), AgentId(1), AgentId(2)), readLog)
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
            assertEquals(3, readLog.size, "Returning to a clean tab must not trigger a metadata read")

            // Switching away to No Selection (all background): catalog burst produces ZERO reads.
            root1.setActive(false)
            catalogChanges.emit(100L)
            advanceTimeBy(1_000.milliseconds)
            runCurrent()
            assertEquals(3, readLog.size)

            // Explicit rename on background root1 forces immediate refresh on root1 ONLY (root2 & child3 unaffected).
            names[AgentId(1)] = "Root 1 Renamed In BG"
            assertNotNull(renameHooks[AgentId(1)]).invoke()
            runCurrent()
            assertEquals(listOf(AgentId(1), AgentId(1), AgentId(2), AgentId(1)), readLog)
            assertEquals("Root 1 Renamed In BG", root1.name.value)

            // In-flight read is NOT cancelled when switching to background; rename arriving mid-read runs right after completion.
            root1.setActive(true)
            val inFlightGate = CompletableDeferred<TabLookup>()
            activeReadGates[AgentId(1)] = inFlightGate
            catalogChanges.emit(101L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(5, readLog.size)
            root1.setActive(false) // Must NOT cancel inFlightGate!
            assertFalse(inFlightGate.isCancelled)
            names[AgentId(1)] = "Root 1 After InFlight Rename"
            assertNotNull(renameHooks[AgentId(1)]).invoke()
            runCurrent()
            assertEquals(5, readLog.size, "Rename must not preempt in-flight read")
            inFlightGate.complete(metadataSnapshot(AgentId(1), "Root 1 Mid", isRoot = true))
            runCurrent()
            assertEquals(6, readLog.size, "Rename during in-flight read must run immediately upon completion")
            assertEquals("Root 1 After InFlight Rename", root1.name.value)

            // Ordinary metadata failure retains last name and allows subsequent refresh to recover.
            root1.setActive(true)
            readErrors[AgentId(1)] = IllegalStateException("transient metadata read failure")
            catalogChanges.emit(102L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(7, readLog.size)
            assertEquals("Root 1 After InFlight Rename", root1.name.value)
            readErrors.remove(AgentId(1))
            names[AgentId(1)] = "Root 1 Recovered"
            catalogChanges.emit(103L)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(8, readLog.size)
            assertEquals("Root 1 Recovered", root1.name.value)

            // Rebinding root1 preserves activeState (here set background before rebind) and never resurrects old tasks.
            root1.awaitReady()
            val previousBinding = root1.current()
            root1.setActive(false)
            val readsBeforeRebind = readLog.size
            previousBinding.failRecovery(BusinessTransportUnavailable("drop"))
            // Retry starts only after the old binding's children have finished shutting down.
            assertEquals(SessionViewStatus.Loading, root1.status.first { it != SessionViewStatus.Ready })
            assertEquals(SessionViewStatus.Ready, root1.status.first { it != SessionViewStatus.Loading })
            assertNotSame(previousBinding, root1.current())
            runCurrent()
            assertEquals(readsBeforeRebind, readLog.size, "Rebound background tab must preserve inactive state and not auto-read")
            // Activating rebound dirty root1 flushes once.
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
            catalogChanges.emit(199L)
            assertEquals(SessionViewStatus.Missing, child3.status.first { it != SessionViewStatus.Ready })
            val childLifecycle = assertIs<PersistedSessionLifecycleState.Failed>(child3.lifecycle.value)
            assertFalse(childLifecycle.retryable)
            assertTrue(childLifecycle.notFound)
            assertEquals(SessionViewStatus.Ready, root1.status.value)
            val child3ReadsAfterNotFound = readLog.count { it == AgentId(3) }
            catalogChanges.emit(200L)
            advanceTimeBy(5_000.milliseconds)
            runCurrent()
            assertEquals(child3ReadsAfterNotFound, readLog.count { it == AgentId(3) }, "Missing tab must not continue metadata reads")

            views.releaseAgent(child3)
        } finally {
            views.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // A56 + 2xA10: BuiltInSessionCore derived state coalescing & 3 mismatch types
    // -------------------------------------------------------------------------

    @Test
    fun derivedReadsRun1xA56And2xA10CoalesceHeadAdvanceAt120msGateOnBarriersAndSkipReloadOnReturnToLoadedKey() = runTest {
        val headFlow = MutableSharedFlow<TimelineHead>(extraBufferCapacity = 16)
        val turnFlow = MutableSharedFlow<TurnState>(extraBufferCapacity = 16)
        val controlsFlow = MutableSharedFlow<ControlsSnapshot>(extraBufferCapacity = 16)
        var stateAtCalls = 0
        var settingsCalls = 0
        var askCalls = 0
        val stateAtKeys = mutableListOf<TimelineHead>()
        var stateGate: CompletableDeferred<AgentStateSnapshot>? = null
        var stateAtCancelled = 0

        val runtime = TestAgentRuntime(
            headFlow = headFlow,
            turnFlow = turnFlow,
            controlsFlow = controlsFlow,
            onStateAt = { pos ->
                stateAtCalls++
                stateAtKeys += TimelineHead(pos.revertClock, pos.commitIndex)
                val gate = stateGate
                if (gate != null) {
                    stateGate = null
                    try {
                        gate.await()
                    } catch (cancelled: CancellationException) {
                        stateAtCancelled++
                        throw cancelled
                    }
                } else {
                    if (pos.commitIndex >= 3) AgentStateSnapshot.UserMessage else AgentStateSnapshot.AssistantFinal
                }
            },
        )
        val storage = TestObservableStorage(
            onGetLast = { range, types, expected ->
                when (types) {
                    AgentCommitType.SettingsTypes -> {
                        settingsCalls++
                        listOf(
                            IndexedAgentCommit(
                                0,
                                testAgentSettings("head-${expected?.value}-${range.last}"),
                                Instant.DISTANT_PAST,
                            ),
                        )
                    }
                    AgentCommitType.AskUserTypes -> {
                        askCalls++
                        emptyList()
                    }
                    else -> emptyList()
                }
            },
        )

        val owner = Job(backgroundScope.coroutineContext[Job])
        val coreScope = CoroutineScope(backgroundScope.coroutineContext + owner)
        val core = BuiltInSessionCore(
            page = coreScope,
            agentId = AgentId(7),
            client = stubNoopHttpClient(),
            invalidate = { throw it },
            jitter = { 1.0 },
            runtime = runtime,
            storageFactory = { storage },
        )

        try {
            runCurrent()
            val k1 = TimelineHead(RevertClock(1L), 1)
            val k2 = TimelineHead(RevertClock(1L), 2)
            val k3 = TimelineHead(RevertClock(1L), 3)

            // First non-null head immediately launches 1xA56 + 2xA10 in parallel.
            val firstGate = CompletableDeferred<AgentStateSnapshot>()
            stateGate = firstGate
            headFlow.emit(k1)
            runCurrent()
            assertEquals(1, stateAtCalls)
            assertEquals(1, settingsCalls)
            assertEquals(1, askCalls)
            assertEquals(listOf(k1), stateAtKeys)

            // Weak-network advance during in-flight k1: k1 is NOT cancelled!
            headFlow.emit(k2)
            headFlow.emit(k3)
            runCurrent()
            assertEquals(0, stateAtCancelled)
            assertEquals(1, stateAtCalls)

            // Release barriers and complete stale k1: k1 must be discarded (NOT Ready, derived NOT published).
            turnFlow.emit(TurnState.NotActive)
            controlsFlow.emit(ControlsSnapshot(0L, emptyList()))
            firstGate.complete(AgentStateSnapshot.AssistantFinal)
            runCurrent()
            assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value, "Stale k1 must not mark core Ready")

            // 119ms after k1 completes: still waiting; at 120ms: reads latest k3 once (1xA56 + 2xA10).
            advanceTimeBy(119.milliseconds)
            runCurrent()
            assertEquals(1, stateAtCalls)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(2, stateAtCalls)
            assertEquals(2, settingsCalls)
            assertEquals(2, askCalls)
            assertEquals(listOf(k1, k3), stateAtKeys)
            assertEquals(AgentCoreSyncState.Ready, core.sync.value)
            assertEquals("head-1-3", core.settings.value.name)

            // Returning to already-loaded key k3 inside the 120ms window skips redundant read.
            headFlow.emit(k2)
            advanceTimeBy(50.milliseconds)
            headFlow.emit(k3)
            advanceTimeBy(200.milliseconds)
            runCurrent()
            assertEquals(2, stateAtCalls, "Returning to already-loaded key must not issue another read")

            // Disconnect / scope cancel cleans up cleanly without further reads.
            owner.cancelAndJoin()
            advanceTimeBy(1_000.milliseconds)
            runCurrent()
            assertEquals(2, stateAtCalls)
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test
    fun derivedBarrierHoldsReadyUntilAllThreeStreamsArrive() = runTest {
        val headFlow = MutableSharedFlow<TimelineHead>(extraBufferCapacity = 4)
        val turnFlow = MutableSharedFlow<TurnState>(extraBufferCapacity = 4)
        val controlsFlow = MutableSharedFlow<ControlsSnapshot>(extraBufferCapacity = 4)

        val runtime = TestAgentRuntime(
            headFlow = headFlow,
            turnFlow = turnFlow,
            controlsFlow = controlsFlow,
            onStateAt = { AgentStateSnapshot.AssistantFinal },
        )
        val storage = TestObservableStorage(
            onGetLast = { _, types, _ ->
                if (types == AgentCommitType.SettingsTypes) {
                    listOf(IndexedAgentCommit(0, testAgentSettings("barrier-ok"), Instant.DISTANT_PAST))
                } else {
                    emptyList()
                }
            },
        )
        val owner = Job(backgroundScope.coroutineContext[Job])
        val core = BuiltInSessionCore(
            page = CoroutineScope(backgroundScope.coroutineContext + owner),
            agentId = AgentId(8),
            client = stubNoopHttpClient(),
            invalidate = { throw it },
            jitter = { 1.0 },
            runtime = runtime,
            storageFactory = { storage },
        )
        try {
            runCurrent()
            headFlow.emit(TimelineHead(RevertClock(1L), 0))
            runCurrent()
            assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)

            turnFlow.emit(TurnState.NotActive)
            runCurrent()
            assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)

            controlsFlow.emit(ControlsSnapshot(0L, emptyList()))
            runCurrent()
            assertEquals(AgentCoreSyncState.Ready, core.sync.value)
            assertEquals("barrier-ok", core.settings.value.name)
        } finally {
            owner.cancelAndJoin()
        }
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
                S.stateAt.id,
            ),
        )

        // 1. Each of the 3 mismatch types retries immediately once (0ms, skipping 120ms) and succeeds.
        for ((label, mismatchError) in mismatchCases) {
            val headFlow = MutableSharedFlow<TimelineHead>(extraBufferCapacity = 8)
            val turnFlow = MutableSharedFlow<TurnState>(extraBufferCapacity = 4)
            val controlsFlow = MutableSharedFlow<ControlsSnapshot>(extraBufferCapacity = 4)
            var stateCalls = 0
            var settingsCalls = 0
            val runtime = TestAgentRuntime(
                headFlow = headFlow,
                turnFlow = turnFlow,
                controlsFlow = controlsFlow,
                onStateAt = {
                    val call = ++stateCalls
                    if (call == 1 && mismatchError is BusinessCallException) throw mismatchError
                    AgentStateSnapshot.AssistantFinal
                },
            )
            val storage = TestObservableStorage(
                onGetLast = { _, types, _ ->
                    if (types == AgentCommitType.SettingsTypes) {
                        val call = ++settingsCalls
                        if (call == 1 && mismatchError !is BusinessCallException) throw mismatchError
                        listOf(IndexedAgentCommit(0, testAgentSettings("ok-$label"), Instant.DISTANT_PAST))
                    } else {
                        emptyList()
                    }
                },
            )
            val owner = Job(backgroundScope.coroutineContext[Job])
            val core = BuiltInSessionCore(
                page = CoroutineScope(backgroundScope.coroutineContext + owner),
                agentId = AgentId(10),
                client = stubNoopHttpClient(),
                invalidate = { throw it },
                jitter = { 1.0 },
                runtime = runtime,
                storageFactory = { storage },
            )
            try {
                runCurrent()
                turnFlow.emit(TurnState.NotActive)
                controlsFlow.emit(ControlsSnapshot(0L, emptyList()))
                headFlow.emit(TimelineHead(RevertClock(1L), 0))
                // Immediate retry happens at 0ms without advancing 120ms!
                runCurrent()
                assertEquals(2, stateCalls, "Expected immediate retry (stateAt) for $label")
                assertEquals(AgentCoreSyncState.Ready, core.sync.value, "Expected Ready for $label")
                assertEquals("ok-$label", core.settings.value.name)
            } finally {
                owner.cancelAndJoin()
            }
        }

        // 2. Consecutive cross-type mismatches share ONE immediate retry budget -> no recursive busy loop;
        //    subsequent head update recovers normally; non-mismatch transient error enters RoundFailure recovery.
        run {
            val headFlow = MutableSharedFlow<TimelineHead>(extraBufferCapacity = 8)
            val turnFlow = MutableSharedFlow<TurnState>(extraBufferCapacity = 4)
            val controlsFlow = MutableSharedFlow<ControlsSnapshot>(extraBufferCapacity = 4)
            var stateAtAttempts = 0
            var failAllOnClock1 = true
            var transientOnClock3 = true
            var roundSubscriptions = 0

            val runtime = TestAgentRuntime(
                headFlow = headFlow,
                turnFlow = turnFlow,
                controlsFlow = controlsFlow,
                onObserveHead = { roundSubscriptions++ },
                onStateAt = { pos ->
                    stateAtAttempts++
                    if (pos.revertClock == RevertClock(1L) && failAllOnClock1) {
                        if (stateAtAttempts == 1) {
                            throw BusinessCallException(
                                BusinessCallFailure.Reported(
                                    BusinessError(BusinessErrorCode.REVERT_CLOCK_MISMATCH, "req-1", BusinessEffect.NotApplied),
                                ),
                                S.stateAt.id,
                            )
                        }
                    }
                    if (pos.revertClock == RevertClock(3L) && transientOnClock3) {
                        transientOnClock3 = false
                        throw BusinessTransportUnavailable("state snapshot network error")
                    }
                    AgentStateSnapshot.AssistantFinal
                },
            )
            val storage = TestObservableStorage(
                onGetLast = { _, types, expected ->
                    if (types == AgentCommitType.SettingsTypes) {
                        if (expected == RevertClock(1L) && failAllOnClock1) {
                            throw CacheNonceMismatch()
                        }
                        listOf(IndexedAgentCommit(0, testAgentSettings("clock-${expected?.value}"), Instant.DISTANT_PAST))
                    } else {
                        emptyList()
                    }
                },
            )
            val owner = Job(backgroundScope.coroutineContext[Job])
            val core = BuiltInSessionCore(
                page = CoroutineScope(backgroundScope.coroutineContext + owner),
                agentId = AgentId(11),
                client = stubNoopHttpClient(),
                invalidate = { throw it },
                jitter = { 1.0 },
                runtime = runtime,
                storageFactory = { storage },
            )
            try {
                runCurrent()
                turnFlow.emit(TurnState.NotActive)
                controlsFlow.emit(ControlsSnapshot(0L, emptyList()))
                headFlow.emit(TimelineHead(RevertClock(1L), 0))
                runCurrent()
                // Attempt 1 (BusinessCallException REVERT_CLOCK_MISMATCH) + Attempt 2 (CacheNonceMismatch) = 2 total, then STOP.
                assertEquals(2, stateAtAttempts)
                assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)

                // Advancing virtual time must NOT busy-loop on the same mismatched key.
                advanceTimeBy(10_000.milliseconds)
                runCurrent()
                assertEquals(2, stateAtAttempts)

                // A new head update recovers via the normal 120ms trailing window.
                failAllOnClock1 = false
                headFlow.emit(TimelineHead(RevertClock(2L), 1))
                runCurrent()
                assertEquals(2, stateAtAttempts)
                advanceTimeBy(120.milliseconds)
                runCurrent()
                assertEquals(3, stateAtAttempts)
                assertEquals(AgentCoreSyncState.Ready, core.sync.value)
                assertEquals("clock-2", core.settings.value.name)

                // Non-mismatch error enters RoundFailure("state snapshot", ...) recovery and reconnects on next round.
                val roundsBeforeFailure = roundSubscriptions
                headFlow.emit(TimelineHead(RevertClock(3L), 2))
                advanceTimeBy(120.milliseconds)
                runCurrent()
                assertEquals(AgentCoreSyncState.Reconnecting, core.sync.value)

                advanceTimeBy(1_500.milliseconds)
                runCurrent()
                assertTrue(roundSubscriptions > roundsBeforeFailure, "Expected round recovery after non-mismatch failure")
                turnFlow.emit(TurnState.NotActive)
                controlsFlow.emit(ControlsSnapshot(1L, emptyList()))
                headFlow.emit(TimelineHead(RevertClock(3L), 2))
                runCurrent()
                assertEquals(AgentCoreSyncState.Ready, core.sync.value)
                assertEquals("clock-3", core.settings.value.name)
            } finally {
                owner.cancelAndJoin()
            }
        }

        // 3. When a new head arrives during the second consecutive mismatch, the new key uses the normal 120ms window (not immediate).
        run {
            val headFlow = MutableSharedFlow<TimelineHead>(extraBufferCapacity = 8)
            val turnFlow = MutableSharedFlow<TurnState>(extraBufferCapacity = 4)
            val controlsFlow = MutableSharedFlow<ControlsSnapshot>(extraBufferCapacity = 4)
            var stateCalls = 0
            val secondMismatchGate = CompletableDeferred<Unit>()
            val secondMismatchEntered = CompletableDeferred<Unit>()
            val runtime = TestAgentRuntime(
                headFlow = headFlow,
                turnFlow = turnFlow,
                controlsFlow = controlsFlow,
                onStateAt = { pos ->
                    val call = ++stateCalls
                    when (call) {
                        1 -> throw RevertClockMismatchException(pos.revertClock, RevertClock(2L))
                        2 -> {
                            secondMismatchEntered.complete(Unit)
                            secondMismatchGate.await()
                            throw CacheNonceMismatch()
                        }
                        else -> AgentStateSnapshot.AssistantFinal
                    }
                },
            )
            val storage = TestObservableStorage(
                onGetLast = { _, types, expected ->
                    if (types == AgentCommitType.SettingsTypes) {
                        listOf(IndexedAgentCommit(0, testAgentSettings("window-${expected?.value}"), Instant.DISTANT_PAST))
                    } else {
                        emptyList()
                    }
                },
            )
            val owner = Job(backgroundScope.coroutineContext[Job])
            val core = BuiltInSessionCore(
                page = CoroutineScope(backgroundScope.coroutineContext + owner),
                agentId = AgentId(12),
                client = stubNoopHttpClient(),
                invalidate = { throw it },
                jitter = { 1.0 },
                runtime = runtime,
                storageFactory = { storage },
            )
            try {
                runCurrent()
                turnFlow.emit(TurnState.NotActive)
                controlsFlow.emit(ControlsSnapshot(0L, emptyList()))
                headFlow.emit(TimelineHead(RevertClock(1L), 0))
                runCurrent()
                assertTrue(secondMismatchEntered.isCompleted)
                assertEquals(2, stateCalls)

                // New head arrives while the second mismatch is still in flight.
                headFlow.emit(TimelineHead(RevertClock(2L), 1))
                secondMismatchGate.complete(Unit)
                runCurrent()
                // Must NOT immediately retry a third time at 0ms; must wait the normal 120ms trailing window.
                assertEquals(2, stateCalls)
                advanceTimeBy(119.milliseconds)
                runCurrent()
                assertEquals(2, stateCalls)
                advanceTimeBy(1.milliseconds)
                runCurrent()
                assertEquals(3, stateCalls)
                assertEquals(AgentCoreSyncState.Ready, core.sync.value)
                assertEquals("window-2", core.settings.value.name)
            } finally {
                owner.cancelAndJoin()
            }
        }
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
        running = false,
        completionStatus = null,
        hasError = false,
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
    agentId: AgentId,
    client: BusinessHttpClient,
    onSessionRenamed: () -> Unit,
    invalidate: (Throwable) -> Unit,
): RpcSessionBinding {
    val head = TimelineHead(RevertClock(1L), 0)
    val bindingClient = object : BusinessHttpClient by client {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>,
            parameters: P,
            body: B,
            mayRetry: () -> Boolean,
        ): R = when (route.id) {
            S.stateAt.id -> AgentStateSnapshot.AssistantFinal
            A.countCommitsIn.id -> 0
            A.getFirstCommitsIn.id -> emptyList<IndexedAgentCommit>()
            A.getLastCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                if (AgentCommitType.SettingsSnapshot in req.types) {
                    listOf(IndexedAgentCommit(0, testAgentSettings("binding-${agentId.value}"), Instant.DISTANT_PAST))
                } else {
                    emptyList<IndexedAgentCommit>()
                }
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

private class TestAgentRuntime(
    private val headFlow: Flow<TimelineHead>,
    private val turnFlow: Flow<TurnState>,
    private val controlsFlow: Flow<ControlsSnapshot>,
    private val onObserveHead: () -> Unit = {},
    private val onStateAt: suspend (AgentStatePosition) -> AgentStateSnapshot,
) : AgentBusiness by httpAgentBusiness(stubNoopHttpClient()) {
    override suspend fun getStateAt(position: AgentStatePosition): AgentStateSnapshot = onStateAt(position)
    override fun observeHead(agentId: AgentId): Flow<TimelineHead> = headFlow.onStart { onObserveHead() }
    override fun observeTurnState(agentId: AgentId): Flow<TurnState> = turnFlow
    override fun observeControlsSnapshot(agentId: AgentId): Flow<ControlsSnapshot> = controlsFlow

}

private class TestObservableStorage(
    private val onGetLast: suspend (IntRange, Set<AgentCommitType>, RevertClock?) -> List<IndexedAgentCommit>,
) : ObservableKodexAgentStorage {
    override val cacheNonce: StateFlow<Long> = MutableStateFlow(1L)
    override val latestIndexFlow: StateFlow<Int> = MutableStateFlow(0)
    override suspend fun currentHead(): TimelineHead = TimelineHead(RevertClock(1L), 0)
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("Unused")
    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int = error("Unused")
    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("Unused")

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = onGetLast(range, types, expectedRevertClock)
}
