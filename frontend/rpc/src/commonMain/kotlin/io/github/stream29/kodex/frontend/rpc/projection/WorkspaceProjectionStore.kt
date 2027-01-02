package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentLanePosition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayFourBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.Known
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadInvalidationReason
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryCoverage
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectedAgentItem
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryCutRegistration
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceCatalogProjectionSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceDurableAggregateReplacements
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/**
 * Single serialized commit host for the frontend workspace projection store (§6.1–§6.4, U15).
 *
 * Architectural guarantees:
 * - Serializes every state mutation strictly through [commitMutex] calling pure
 *   [WorkspaceProjectionReducer.reduce]; network I/O, stream opening, and retry backoff NEVER
 *   execute inside [commitMutex].
 * - Owns the single authoritative [state] (`StateFlow<WorkspaceProjectionState>`) consumed across
 *   Tasks, Sessions, Schedules, Subagents, Tabs, and CurrentSession without duplicate writable copies.
 * - Orchestrates the single G168 [WorkspaceG168StreamDriver] (advancing `confirmedCursor` strictly
 *   after atomic reducer commit), target-scoped A72 [NonPersonalAgentStateDriver]s, personal A52
 *   [PersonalDetailBarrierTracker]s (2s idle grace & causal command barriers), and parallel G121
 *   [WorkspaceTabBatchLoader]s.
 * - Provides read-only [WorkspaceCatalogProjectionSnapshot] and transitional [AgentSummary]
 *   projections until U19/U21 retire legacy summary consumers.
 */
internal class WorkspaceProjectionStore(
    parentScope: CoroutineScope,
    initialOwner: ProjectionOwner? = null,
    private val openWorkspaceStream: ((WorkspaceSubscribeRequest) -> Flow<WorkspaceFrame>)? = null,
    private val openNonPersonalStateStream: ((AgentId) -> Flow<AgentStateFrame>)? = null,
    private val openPersonalDetailStream: ((AgentId) -> Flow<AgentDetailFrame>)? = null,
    private val confirmDetailBeforeGraceExpiry: (suspend (AgentId, Long) -> AgentDetailFrame?)? = null,
    private val fetchTabBatch: (suspend (List<AgentId>) -> TabBatchReply<AgentRead>)? = null,
    private val maxActiveEntries: Int? = null,
    private val backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
    private val detailIdleGraceDuration: Duration = DefaultDetailIdleGraceDuration,
    private val stopSignals: Flow<Unit> = emptyFlow(),
    private val onlineWakeups: Flow<Unit> = emptyFlow(),
    private val onWorkspaceTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
    private val onNonPersonalTerminalStop: suspend (AgentId, WorkspaceTerminalStop) -> Unit = { _, _ -> },
    private val onNonPersonalRejection: suspend (AgentId, AgentStateFrameRejection) -> Unit = { _, _ -> },
    private val onDetailBarrierDecision: suspend (AgentId, AgentDetailCommandBarrier, AgentDetailBarrierDecision) -> Unit = { _, _, _ -> },
    private val onDetailBarrierUnknown: suspend (PersonalDetailBarrierUnknown) -> Unit = {},
    private val onDetailAcpOptionsTransition: suspend (AgentId, AgentDetailAcpOptionsTransition) -> Unit = { _, _ -> },
    private val onDetailRoundRejected: suspend (AgentId, AgentDetailFrameRejection) -> Unit = { _, _ -> },
    private val onAcpResourceRefreshRequired: suspend () -> Unit = {},
    private val onTabBatchTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
) : AutoCloseable {

    private val storeJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val storeScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + storeJob)

    private val commitMutex = Mutex()
    private val driverMutex = Mutex()
    private val closed = MutableStateFlow(false)

    private val _state = MutableStateFlow(
        if (initialOwner == null) WorkspaceProjectionState.Empty else WorkspaceProjectionState.forOwner(initialOwner),
    )

    /** Single normalized workspace projection state stream (§6.1). */
    val state: StateFlow<WorkspaceProjectionState> = _state.asStateFlow()

    /** Current G168 personal-workspace connection phase projected from [state]. */
    val connectionPhase: StateFlow<WorkspaceConnectionPhase> = _state
        .map { it.connection.phase }
        .distinctUntilChanged()
        .stateIn(
            scope = storeScope,
            started = SharingStarted.Eagerly,
            initialValue = _state.value.connection.phase,
        )

    private var g168Driver: WorkspaceG168StreamDriver? = null
    private val nonPersonalDrivers = LinkedHashMap<AgentId, NonPersonalAgentStateDriver>()
    private val detailTrackers = LinkedHashMap<AgentId, DetailTrackerBinding>()
    private val tabBatchLoader: WorkspaceTabBatchLoader<AgentRead>? = fetchTabBatch?.let { fetcher ->
        WorkspaceTabBatchLoader(
            fetchBatch = fetcher,
            backoffPolicy = backoffPolicy,
            shouldStop = { closed.value },
            stopSignals = stopSignals,
            onlineWakeups = onlineWakeups,
            onBatchCompleted = { outcome ->
                dispatch(WorkspaceProjectionAction.ApplyTabBatchOutcome(outcome))
            },
            onTerminalStop = onTabBatchTerminalStop,
        )
    }

    private data class DetailTrackerBinding(
        val tracker: PersonalDetailBarrierTracker,
        val collectorJob: Job?,
    )

    // -------------------------------------------------------------------------
    // Serialized pure reducer commit boundary (zero I/O inside commitMutex)
    // -------------------------------------------------------------------------

    /**
     * Atomically reduces [action] against the latest [WorkspaceProjectionState] under [commitMutex]
     * and publishes the next immutable snapshot before running post-commit notifications outside the lock.
     */
    suspend fun dispatch(action: WorkspaceProjectionAction): WorkspaceReduceOutcome {
        val outcome = commitMutex.withLock {
            val current = _state.value
            val reduced = WorkspaceProjectionReducer.reduce(current, action)
            if (reduced.state !== current) {
                _state.value = reduced.state
            }
            reduced
        }
        runPostCommitEffects(action, outcome)
        return outcome
    }

    /** Returns the latest immutable workspace snapshot synchronously. */
    fun snapshot(): WorkspaceProjectionState = _state.value

    /**
     * Captures a consistent [QueryCutRegistration] (`H_start`, `startCursor`, `bindingToken`,
     * `localMutationEpoch`) under [commitMutex] BEFORE issuing a personal pagination RPC (§5.3, §5.5).
     * Returns `null` if G168 has not yet established a confirmed cursor.
     */
    suspend fun captureQueryCutRegistration(): QueryCutRegistration? = commitMutex.withLock {
        val current = _state.value
        val cursor = current.connection.confirmedCursor ?: return@withLock null
        QueryCutRegistration(
            minWatermark = current.connection.confirmedWatermark,
            startCursor = cursor,
            bindingToken = current.connection.bindingToken,
            localMutationEpoch = current.localMutationEpoch,
        )
    }

    // -------------------------------------------------------------------------
    // G168 single personal-workspace stream driver lifecycle
    // -------------------------------------------------------------------------

    /** Starts the single G168 stream driver (idempotent while active). */
    suspend fun startWorkspaceStream(): Job? {
        val openStream = openWorkspaceStream ?: return null
        return driverMutex.withLock {
            check(!closed.value) { "WorkspaceProjectionStore has already been closed." }
            val existing = g168Driver
            if (existing != null) {
                return@withLock existing.start(storeScope)
            }
            val driver = WorkspaceG168StreamDriver(
                openStream = openStream,
                readConfirmedCursor = { commitMutex.withLock { _state.value.connection.confirmedCursor } },
                onFrame = { frame ->
                    val outcome = dispatch(WorkspaceProjectionAction.IncomingWorkspaceFrame(frame))
                    outcome.frameVerdict ?: FrameApplyVerdict.Accepted
                },
                expectedOwner = { _state.value.owner },
                readConfirmedWatermark = { commitMutex.withLock { _state.value.connection.confirmedWatermark } },
                maxActiveEntries = maxActiveEntries,
                backoffPolicy = backoffPolicy,
                shouldStop = { closed.value },
                stopSignals = stopSignals,
                onlineWakeups = onlineWakeups,
                onAttemptStarting = { _, request ->
                    val mode = request.cursor?.let { WorkspaceSubscribeMode.Resume(it) } ?: WorkspaceSubscribeMode.Fresh
                    dispatch(WorkspaceProjectionAction.StreamAttemptStarted(mode, maxActiveEntries))
                },
                onResyncRequested = { reason, detail ->
                    dispatch(
                        WorkspaceProjectionAction.RequestResync(
                            reason = reason ?: ProjectionResyncReason.ReplayUnavailable,
                            detail = detail,
                        ),
                    )
                },
                onAttemptInterrupted = { _, willRetry, _ ->
                    if (willRetry) {
                        dispatch(WorkspaceProjectionAction.ConnectionPhaseChanged(WorkspaceConnectionPhase.Reconnecting))
                    }
                },
                onTerminalStop = { stop ->
                    dispatch(WorkspaceProjectionAction.WorkspaceStreamEnded(terminalStop = stop))
                    onWorkspaceTerminalStop(stop)
                },
            )
            g168Driver = driver
            driver.start(storeScope)
        }
    }

    /** Signals an immediate G168 resync (revoking old delivery authority and reconnecting from baseline). */
    suspend fun requestWorkspaceResync(
        reason: ProjectionResyncReason = ProjectionResyncReason.ReplayUnavailable,
        detail: String? = null,
    ): WorkspaceReduceOutcome {
        val outcome = dispatch(WorkspaceProjectionAction.RequestResync(reason, detail))
        driverMutex.withLock { g168Driver }?.requestResync(reason, detail)
        return outcome
    }

    /** Wakes active G168 and A72 drivers early from reconnect backoff (e.g. network online event). */
    suspend fun wakeReconnects() {
        val (g168, nonPersonal) = driverMutex.withLock {
            g168Driver to nonPersonalDrivers.values.toList()
        }
        g168?.wakeReconnect()
        for (driver in nonPersonal) {
            driver.wakeReconnect()
        }
    }

    /** Stops and releases the active G168 stream driver without closing the entire store. */
    suspend fun stopWorkspaceStream() {
        val driver = driverMutex.withLock {
            g168Driver.also { g168Driver = null }
        }
        driver?.close()
        dispatch(WorkspaceProjectionAction.ConnectionPhaseChanged(WorkspaceConnectionPhase.Closed))
    }

    // -------------------------------------------------------------------------
    // A72 non-personal target observation driver pool (§4.5)
    // -------------------------------------------------------------------------

    /**
     * Binds and starts an isolated target-scoped A72 [NonPersonalAgentStateDriver] for [binding].
     * Strictly isolated from personal `agents`, `activeSet`, and `H_agent`.
     */
    suspend fun observeNonPersonalTarget(binding: AgentStateTargetBinding): Job? {
        dispatch(WorkspaceProjectionAction.BindNonPersonalTarget(binding))
        val openStream = openNonPersonalStateStream ?: return null
        return driverMutex.withLock {
            check(!closed.value) { "WorkspaceProjectionStore has already been closed." }
            nonPersonalDrivers[binding.targetAgentId]?.let { existing ->
                return@withLock existing.start(storeScope)
            }
            val driver = NonPersonalAgentStateDriver(
                binding = binding,
                openStream = openStream,
                onStep = { step ->
                    val input = stepToNonPersonalWireInput(step)
                    if (input != null) {
                        dispatch(
                            WorkspaceProjectionAction.IncomingNonPersonalWireInput(
                                agentId = binding.targetAgentId,
                                input = input,
                            ),
                        )
                    }
                },
                backoffPolicy = backoffPolicy,
                shouldStop = { closed.value },
                stopSignals = stopSignals,
                onlineWakeups = onlineWakeups,
                onRejection = { reason ->
                    onNonPersonalRejection(binding.targetAgentId, reason)
                },
                onTerminalStop = { stop ->
                    dispatch(WorkspaceProjectionAction.NonPersonalStreamStopped(binding.targetAgentId, stop))
                    onNonPersonalTerminalStop(binding.targetAgentId, stop)
                },
            )
            nonPersonalDrivers[binding.targetAgentId] = driver
            driver.start(storeScope)
        }
    }

    /** Stops and removes an isolated non-personal A72 target driver and releases its store entry. */
    suspend fun releaseNonPersonalTarget(agentId: AgentId): WorkspaceReduceOutcome {
        val driver = driverMutex.withLock { nonPersonalDrivers.remove(agentId) }
        driver?.close()
        return dispatch(WorkspaceProjectionAction.ReleaseNonPersonalTarget(agentId))
    }

    /** Records a manager-scoped G106 read-only direct-child snapshot strictly inside `nonPersonalTargets`. */
    suspend fun applyManagerSubagentsSnapshot(
        parentAgentId: AgentId,
        snapshot: SubagentsSnapshot,
    ): WorkspaceReduceOutcome = dispatch(
        WorkspaceProjectionAction.ApplyManagerSubagentsSnapshot(parentAgentId, snapshot),
    )

    // -------------------------------------------------------------------------
    // Personal A52 detail observation & 2s idle-grace command barriers (§4.4)
    // -------------------------------------------------------------------------

    /**
     * Updates foreground A52 detail observation demand for personal [agentId].
     * Switching away from foreground NEVER drops pending command settlement barriers (§4.4).
     */
    suspend fun setPersonalDetailForeground(agentId: AgentId, isForeground: Boolean) {
        val tracker = if (isForeground) {
            getOrCreateDetailTracker(agentId)
        } else {
            driverMutex.withLock { detailTrackers[agentId]?.tracker }
        }
        tracker?.setForeground(isForeground)
        if (!isForeground) {
            cleanupIdleDetailTrackerIfUnused(agentId)
        }
    }

    /**
     * Registers a post-admission causal [AgentDetailCommandBarrier] on personal [agentId]'s active
     * A52 observation round, driving the 2s idle-grace timer strictly inside [PersonalDetailBarrierTracker].
     */
    suspend fun registerPersonalCommandBarrier(
        agentId: AgentId,
        commandId: String,
        admittedControlsVersion: Long,
        observationRoundToken: Long? = null,
    ): AgentDetailBarrierDecision {
        val tracker = getOrCreateDetailTracker(agentId)
        val roundToken = observationRoundToken
            ?: tracker.currentObservationRoundToken()
            ?: _state.value.detailCoverage[agentId]?.activeRoundToken
            ?: 0L
        val barrier = AgentDetailCommandBarrier(
            commandId = commandId,
            admittedControlsVersion = admittedControlsVersion,
            observationRoundToken = roundToken,
        )
        dispatch(WorkspaceProjectionAction.RegisterDetailCommandBarrier(agentId, barrier))
        return tracker.registerCommandBarrier(barrier)
    }

    /** Resolves a tracked personal command barrier as settled by an authoritative external business outcome. */
    suspend fun resolvePersonalCommandBarrier(agentId: AgentId, commandId: String): Boolean {
        val tracker = driverMutex.withLock { detailTrackers[agentId]?.tracker }
        val settled = tracker?.resolveCommandSettled(commandId) ?: false
        dispatch(WorkspaceProjectionAction.ResolveDetailCommandBarrier(agentId, commandId))
        cleanupIdleDetailTrackerIfUnused(agentId)
        return settled
    }

    /** Returns the active A52 observation round token for personal [agentId], if currently open. */
    suspend fun currentDetailObservationRoundToken(agentId: AgentId): Long? {
        val tracker = driverMutex.withLock { detailTrackers[agentId]?.tracker }
        return tracker?.currentObservationRoundToken() ?: _state.value.detailCoverage[agentId]?.activeRoundToken
    }

    /** Clears the personal ACP options refresh flag after an out-of-band options snapshot refetch completes. */
    suspend fun markDetailAcpOptionsRefreshed(agentId: AgentId): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.MarkDetailAcpOptionsRefreshed(agentId))

    // -------------------------------------------------------------------------
    // G121 independent parallel tab batch hydration (§6.3)
    // -------------------------------------------------------------------------

    /** Launches G121 batched tab hydration asynchronously without blocking G168 or foreground UI. */
    fun launchTabBatchLoad(
        agentIds: Collection<AgentId>,
    ): Deferred<WorkspaceTabBatchLoadReport<AgentRead>>? =
        tabBatchLoader?.launchBatches(storeScope, agentIds)

    /** Executes G121 batched tab hydration (max 100 IDs/batch, concurrency 4), committing each batch independently. */
    suspend fun loadTabsBatched(
        agentIds: Collection<AgentId>,
    ): WorkspaceTabBatchLoadReport<AgentRead>? =
        tabBatchLoader?.loadBatches(agentIds)

    // -------------------------------------------------------------------------
    // High-level ergonomic action helpers (Tabs, Deletions, Pagination, External)
    // -------------------------------------------------------------------------

    suspend fun bindOwner(owner: ProjectionOwner): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.BindOwner(owner))

    suspend fun confirmLocalDeletion(
        target: DeletionBarrierTarget,
        deletedAt: AgentLanePosition? = null,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ConfirmLocalDeletion(target, deletedAt))

    suspend fun reclaimDeletionBarriers(): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ReclaimDeletionBarriers)

    suspend fun registerInFlightPageRead(
        registration: WorkspaceInFlightPageRegistration,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.RegisterInFlightPageRead(registration))

    suspend fun applyPageReadReply(reply: WorkspacePageReadReply): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ApplyPageReadReply(reply))

    suspend fun cancelInFlightPageRead(
        queryKey: PersonalQueryKey,
        reason: PageReadInvalidationReason = PageReadInvalidationReason.BindingOrKeyChanged,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.CancelInFlightPageRead(queryKey, reason))

    suspend fun advanceQuerySegment(queryKey: PersonalQueryKey): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.AdvanceQuerySegment(queryKey))

    suspend fun updatePartitionRetention(
        queryKey: PersonalQueryKey,
        retention: CatalogPartitionRetention,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.UpdatePartitionRetention(queryKey, retention))

    suspend fun releaseQueryPartition(queryKey: PersonalQueryKey): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ReleaseQueryPartition(queryKey))

    suspend fun enforceCatalogBudget(
        maxCatalogAgents: Int = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.EnforceCatalogBudget(maxCatalogAgents))

    suspend fun hydrateDurableAggregates(
        replacements: WorkspaceDurableAggregateReplacements,
        cut: AgentWatermark,
        completeSessionGroups: Set<SessionGroupAggregateKey> = emptySet(),
        completeEnvironmentSessions: Set<WorkspaceEnvironmentSessionKey> = emptySet(),
    ): WorkspaceReduceOutcome = dispatch(
        WorkspaceProjectionAction.HydrateDurableAggregates(
            replacements = replacements,
            cut = cut,
            completeSessionGroups = completeSessionGroups,
            completeEnvironmentSessions = completeEnvironmentSessions,
        ),
    )

    suspend fun openTab(
        tabId: String,
        agentId: AgentId,
        scope: WorkspaceTabScope,
        makeActive: Boolean = true,
        expectedIdentity: AgentIdentity? = null,
    ): WorkspaceReduceOutcome {
        val outcome = dispatch(
            WorkspaceProjectionAction.OpenTab(tabId, agentId, scope, makeActive, expectedIdentity),
        )
        syncDetailForegroundDemands(outcome.state)
        return outcome
    }

    suspend fun selectActiveTab(tabId: String?): WorkspaceReduceOutcome {
        val outcome = dispatch(WorkspaceProjectionAction.SelectActiveTab(tabId))
        syncDetailForegroundDemands(outcome.state)
        return outcome
    }

    suspend fun closeTab(tabId: String): WorkspaceReduceOutcome {
        val priorTab = _state.value.tabs[tabId]
        val outcome = dispatch(WorkspaceProjectionAction.CloseTab(tabId))
        syncDetailForegroundDemands(outcome.state)
        if (priorTab != null &&
            priorTab.scope == WorkspaceTabScope.NonPersonal &&
            priorTab.agentId !in outcome.state.nonPersonalTargets
        ) {
            val driver = driverMutex.withLock { nonPersonalDrivers.remove(priorTab.agentId) }
            driver?.close()
        }
        return outcome
    }

    suspend fun applyEnvironmentsBaseline(descriptors: List<EnvironmentDescriptor>): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ApplyEnvironmentsBaseline(descriptors))

    suspend fun clearEnvironmentsBaseline(): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ClearEnvironmentsBaseline)

    suspend fun applyAcpResourcesSnapshot(
        clients: List<AcpClientConfig>,
        watermark: ResourceWatermark? = null,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.ApplyAcpResourcesSnapshot(clients, watermark))

    suspend fun markAcpResourcesRefreshRequired(
        watermark: ResourceWatermark? = null,
    ): WorkspaceReduceOutcome =
        dispatch(WorkspaceProjectionAction.MarkAcpResourcesRefreshRequired(watermark))

    // -------------------------------------------------------------------------
    // Derived read-only projections (Tasks / Sessions / Schedules / Subagents / Tabs)
    // -------------------------------------------------------------------------

    fun agentRecord(agentId: AgentId): WorkspaceAgentRecord? = _state.value.agents[agentId]

    fun agentProjection(agentId: AgentId): AgentProjection? =
        _state.value.agents[agentId]?.projection ?: _state.value.nonPersonalTargets[agentId]?.projection

    fun activeProjections(): List<AgentProjection> = _state.value.activeProjections()

    fun reachableAgentIds(): Set<AgentId> = _state.value.reachableAgentIds()

    fun displayTasksFourBuckets(
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        environmentId: String? = null,
    ): AlignedAggregateResult<DisplayFourBucketCounts> =
        _state.value.displayTasksFourBuckets(filter, environmentId)

    fun displaySessionGroupAggregate(
        cwd: AgentCwd,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): AlignedAggregateResult<DisplaySessionGroupAggregate> =
        _state.value.displaySessionGroupAggregate(cwd, filter)

    fun displayEnvironmentSessionAggregate(
        environmentId: String,
        filter: RootLifecycleFilter = RootLifecycleFilter(),
    ): AlignedAggregateResult<DisplayEnvironmentSessionAggregate> =
        _state.value.displayEnvironmentSessionAggregate(environmentId, filter)

    fun displaySubagentParentAggregate(
        parentAgentId: AgentId,
    ): AlignedAggregateResult<DisplaySubagentParentAggregate> =
        _state.value.displaySubagentParentAggregate(parentAgentId)

    fun displayScheduleEnvironmentAggregate(
        environmentId: String,
    ): AlignedAggregateResult<DisplayScheduleEnvironmentAggregate> =
        _state.value.displayScheduleEnvironmentAggregate(environmentId)

    fun directSubagentsFor(parentAgentId: AgentId): PersonalDirectSubagentsDerivation =
        _state.value.directSubagentsFor(parentAgentId)

    fun hiddenIdleCount(
        filter: RootLifecycleFilter = RootLifecycleFilter(),
        environmentId: String? = null,
    ): Long? = _state.value.hiddenIdleCount(filter, environmentId)

    // -------------------------------------------------------------------------
    // U16 Catalog Projection Snapshot & transitional AgentSummary adapters (U19/U21)
    // -------------------------------------------------------------------------

    /** Projects a read-only [WorkspaceCatalogProjectionSnapshot] for U16 Tasks & Sessions ViewModels. */
    fun catalogProjectionSnapshot(): WorkspaceCatalogProjectionSnapshot =
        _state.value.toCatalogProjectionSnapshot()

    /** Continuous [StateFlow] of [WorkspaceCatalogProjectionSnapshot] derived from the single store state. */
    fun catalogProjectionStateFlow(): StateFlow<WorkspaceCatalogProjectionSnapshot> = _state
        .map { it.toCatalogProjectionSnapshot() }
        .distinctUntilChanged()
        .stateIn(
            scope = storeScope,
            started = SharingStarted.Eagerly,
            initialValue = _state.value.toCatalogProjectionSnapshot(),
        )

    /** Transitional read-only [AgentSummary] lookup for one Agent (personal first, then isolated non-personal). */
    fun legacyAgentSummaryOrNull(agentId: AgentId): AgentSummary? {
        val snap = _state.value
        snap.agents[agentId]?.let { return it.toLegacyAgentSummary(snap.environments) }
        snap.nonPersonalTargets[agentId]?.projection?.let { return it.toLegacyAgentSummary(snap.environments) }
        return null
    }

    /** Transitional read-only `Map<AgentId, AgentSummary>` snapshot without duplicating writable state. */
    fun legacyAgentSummaries(): Map<AgentId, AgentSummary> = _state.value.toLegacyAgentSummaries()

    /** Transitional read-only `Flow<Map<AgentId, AgentSummary>>` for U19/U21 migration consumers. */
    fun legacySummariesFlow(): Flow<Map<AgentId, AgentSummary>> = _state
        .map { it.toLegacyAgentSummaries() }
        .distinctUntilChanged()

    // -------------------------------------------------------------------------
    // Shutdown
    // -------------------------------------------------------------------------

    /** Structured graceful close awaiting all drivers and detail trackers before cancelling the store scope. */
    suspend fun closeAndJoin() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        val (g168, nonPersonal, trackers) = driverMutex.withLock {
            val g = g168Driver.also { g168Driver = null }
            val np = nonPersonalDrivers.values.toList().also { nonPersonalDrivers.clear() }
            val dt = detailTrackers.values.toList().also { detailTrackers.clear() }
            Triple(g, np, dt)
        }
        g168?.close()
        for (driver in nonPersonal) driver.close()
        for (binding in trackers) {
            binding.collectorJob?.cancel()
            binding.tracker.close()
        }
        storeJob.cancel()
        storeJob.join()
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        storeJob.cancel()
    }

    // -------------------------------------------------------------------------
    // Private coordination helpers
    // -------------------------------------------------------------------------

    private suspend fun runPostCommitEffects(
        action: WorkspaceProjectionAction,
        outcome: WorkspaceReduceOutcome,
    ) {
        if (outcome.acpResourceRefreshRequired) {
            onAcpResourceRefreshRequired()
        }
        // Only trigger out-of-band driver resync when resync wasn't already returned via G168 onFrame verdict.
        if (outcome.requiresResync && action !is WorkspaceProjectionAction.IncomingWorkspaceFrame) {
            driverMutex.withLock { g168Driver }?.requestResync(outcome.resyncReason, outcome.resyncDetail)
        }
    }

    private suspend fun getOrCreateDetailTracker(agentId: AgentId): PersonalDetailBarrierTracker =
        driverMutex.withLock {
            check(!closed.value) { "WorkspaceProjectionStore has already been closed." }
            detailTrackers[agentId]?.let { return@withLock it.tracker }
            val tracker = PersonalDetailBarrierTracker(
                agentId = agentId,
                timerScope = storeScope,
                idleGraceDuration = detailIdleGraceDuration,
                confirmBeforeGraceExpiry = confirmDetailBeforeGraceExpiry,
                onBarrierDecision = { barrier, decision ->
                    onDetailBarrierDecision(agentId, barrier, decision)
                },
                onBarrierUnknown = { unknown ->
                    dispatch(WorkspaceProjectionAction.ResolveDetailCommandBarrier(unknown.agentId, unknown.barrier.commandId))
                    onDetailBarrierUnknown(unknown)
                },
                onAcpOptionsTransition = { transition ->
                    onDetailAcpOptionsTransition(agentId, transition)
                },
                onRoundRejected = { rejection ->
                    onDetailRoundRejected(agentId, rejection)
                },
            )
            val openDetail = openPersonalDetailStream
            val collectorJob = if (openDetail != null) {
                storeScope.launch {
                    tracker.collectDetailStream(
                        openStream = { id ->
                            flow {
                                val roundToken = tracker.currentObservationRoundToken()
                                if (roundToken != null) {
                                    dispatch(WorkspaceProjectionAction.BeginDetailObservationRound(id, roundToken))
                                }
                                openDetail(id).collect { frame ->
                                    if (roundToken != null) {
                                        dispatch(
                                            WorkspaceProjectionAction.IncomingDetailWireInput(
                                                agentId = id,
                                                observationRoundToken = roundToken,
                                                input = AgentDetailWireInput.Frame(frame),
                                            ),
                                        )
                                    }
                                    emit(frame)
                                }
                                if (roundToken != null) {
                                    dispatch(
                                        WorkspaceProjectionAction.IncomingDetailWireInput(
                                            agentId = id,
                                            observationRoundToken = roundToken,
                                            input = AgentDetailWireInput.EndOfStream,
                                        ),
                                    )
                                }
                            }
                        },
                        backoffPolicy = backoffPolicy,
                        shouldStop = { closed.value },
                        stopSignals = stopSignals,
                        onlineWakeups = onlineWakeups,
                    )
                }
            } else {
                null
            }
            detailTrackers[agentId] = DetailTrackerBinding(tracker = tracker, collectorJob = collectorJob)
            tracker
        }

    private suspend fun cleanupIdleDetailTrackerIfUnused(agentId: AgentId) {
        val candidate = driverMutex.withLock { detailTrackers[agentId] } ?: return
        if (candidate.tracker.shouldObserve.value) return
        val removed = driverMutex.withLock {
            val current = detailTrackers[agentId]
            if (current === candidate && !current.tracker.shouldObserve.value) {
                detailTrackers.remove(agentId)
            } else {
                null
            }
        } ?: return
        removed.collectorJob?.cancel()
        removed.tracker.close()
    }

    private suspend fun syncDetailForegroundDemands(state: WorkspaceProjectionState) {
        val foregroundIds = state.tabs.values
            .filter { it.scope == WorkspaceTabScope.Personal && it.isActiveTab }
            .mapTo(HashSet()) { it.agentId }
        val existingIds = driverMutex.withLock { detailTrackers.keys.toList() }
        for (id in existingIds) {
            if (id !in foregroundIds) {
                setPersonalDetailForeground(id, isForeground = false)
            }
        }
        for (fgId in foregroundIds) {
            setPersonalDetailForeground(fgId, isForeground = true)
        }
    }
}

// -----------------------------------------------------------------------------
// Pure read-only projection & transitional legacy adapters
// -----------------------------------------------------------------------------

/** Projects normalized [WorkspaceProjectionState] into a U16 [WorkspaceCatalogProjectionSnapshot]. */
internal fun WorkspaceProjectionState.toCatalogProjectionSnapshot(): WorkspaceCatalogProjectionSnapshot {
    val isReady = connection.confirmedCursor != null ||
        agents.isNotEmpty() ||
        queryCoverage.isNotEmpty() ||
        durableAggregates.tasksByKey.isNotEmpty() ||
        durableAggregates.sessionGroupsByKey.isNotEmpty()

    val projectedAgents = LinkedHashMap<AgentId, ProjectedAgentItem>(agents.size)
    for ((id, record) in agents) {
        projectedAgents[id] = ProjectedAgentItem(
            durable = record.durable,
            projection = record.projection,
        )
    }

    val tasksCov = LinkedHashMap<PersonalQueryKey.TasksPartition, PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>()
    val groupsCov = LinkedHashMap<PersonalQueryKey.SessionGroups, PersonalQueryCoverage<AgentCwd, DurableSortKey.SessionGroupHeadKey>>()
    val groupsPrefixComplete = LinkedHashMap<PersonalQueryKey.SessionGroups, Boolean>()
    val pagesCov = LinkedHashMap<PersonalQueryKey.SessionGroupPage, PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>()

    for ((_, part) in queryCoverage) {
        when (part) {
            is WorkspaceQueryPartitionCoverage.Tasks -> tasksCov[part.queryKey] = part.coverage
            is WorkspaceQueryPartitionCoverage.SessionGroups -> {
                groupsCov[part.queryKey] = part.coverage
                groupsPrefixComplete[part.queryKey] = part.prefixComplete
            }
            is WorkspaceQueryPartitionCoverage.SessionGroupPage -> pagesCov[part.queryKey] = part.coverage
            is WorkspaceQueryPartitionCoverage.SubagentsHistory,
            is WorkspaceQueryPartitionCoverage.Schedules,
            -> Unit
        }
    }

    return WorkspaceCatalogProjectionSnapshot(
        ready = isReady,
        aligned = durableAggregates.aligned,
        agents = projectedAgents,
        activeSet = activeSet,
        environments = if (environments.hasBaseline) environments.descriptors.values.toList() else emptyList(),
        tasksDurableByKey = durableAggregates.tasksByKey,
        sessionGroupsDurableByKey = durableAggregates.sessionGroupsByKey,
        environmentSessionsDurableByKey = durableAggregates.environmentSessionsByKey,
        tasksCoverage = tasksCov,
        sessionGroupsCoverage = groupsCov,
        sessionGroupsPrefixComplete = groupsPrefixComplete,
        sessionGroupPageCoverage = pagesCov,
        failure = connection.terminalStop?.cause,
    )
}

/** Transitional adapter projecting one normalized [WorkspaceAgentRecord] to legacy [AgentSummary] (for U19/U21). */
internal fun WorkspaceAgentRecord.toLegacyAgentSummary(
    environments: WorkspaceEnvironmentState,
): AgentSummary {
    val running = when (live) {
        is LiveTurnState.Active -> true
        is LiveTurnState.Idle -> false
        null -> null
    }
    return AgentSummary(
        agentId = durable.identity.agentId,
        rootAgentId = durable.identity.rootAgentId,
        parentAgentId = Known(durable.identity.parentAgentId),
        name = Known(durable.name),
        cwd = Known(durable.cwd),
        environmentId = durable.cwd.environmentId,
        lifecycle = Known(durable.lifecycle),
        running = running,
        durablePosition = durable.durablePhase.toLegacyAgentStateValueOrNull(),
        hasPendingAsk = durable.hasPendingAsk,
        awaitingEvent = durable.awaitingEvent,
        hasError = durable.hasError,
        runnerKind = durable.runnerRef.kind,
        clientConfigId = Known(durable.runnerRef.clientConfigId),
        createdAt = Known(durable.createdAt),
        updatedAt = Known(durable.updatedAt),
        online = environments.reachabilityOf(durable.cwd.environmentId).toLegacyOnlineOrNull(),
    )
}

/** Transitional adapter projecting one [AgentProjection] (e.g. non-personal A72 target) to legacy [AgentSummary]. */
internal fun AgentProjection.toLegacyAgentSummary(
    environments: WorkspaceEnvironmentState,
): AgentSummary = AgentSummary(
    agentId = durable.identity.agentId,
    rootAgentId = durable.identity.rootAgentId,
    parentAgentId = Known(durable.identity.parentAgentId),
    name = Known(durable.name),
    cwd = Known(durable.cwd),
    environmentId = durable.cwd.environmentId,
    lifecycle = Known(durable.lifecycle),
    running = live is LiveTurnState.Active,
    durablePosition = durable.durablePhase.toLegacyAgentStateValueOrNull(),
    hasPendingAsk = durable.hasPendingAsk,
    awaitingEvent = durable.awaitingEvent,
    hasError = durable.hasError,
    runnerKind = durable.runnerRef.kind,
    clientConfigId = Known(durable.runnerRef.clientConfigId),
    createdAt = Known(durable.createdAt),
    updatedAt = Known(durable.updatedAt),
    online = environments.reachabilityOf(durable.cwd.environmentId).toLegacyOnlineOrNull(),
)

/** Transitional adapter projecting the entire workspace state to a read-only `Map<AgentId, AgentSummary>`. */
internal fun WorkspaceProjectionState.toLegacyAgentSummaries(): Map<AgentId, AgentSummary> {
    if (agents.isEmpty() && nonPersonalTargets.isEmpty()) return emptyMap()
    val result = LinkedHashMap<AgentId, AgentSummary>(agents.size + nonPersonalTargets.size)
    for ((id, entry) in nonPersonalTargets) {
        val proj = entry.projection ?: continue
        result[id] = proj.toLegacyAgentSummary(environments)
    }
    for ((id, record) in agents) {
        result[id] = record.toLegacyAgentSummary(environments)
    }
    return result
}

private fun DurablePhase.toLegacyAgentStateValueOrNull(): AgentStateValue? = when (this) {
    DurablePhase.Empty -> AgentStateValue.Empty
    DurablePhase.UserMessage -> AgentStateValue.UserMessage
    DurablePhase.AssistantCommentary -> AgentStateValue.AssistantMessage
    DurablePhase.CompletedSuccess -> AgentStateValue.Completed.Success
    DurablePhase.CompletedFailure -> AgentStateValue.Completed.Failure(reason = null, cancelled = false)
    DurablePhase.CompletedCancelled -> AgentStateValue.Completed.Failure(reason = null, cancelled = true)
    DurablePhase.ToolCompleted -> AgentStateValue.ToolCompleted
    DurablePhase.Resuming -> AgentStateValue.Resuming
    // ToolPending / AwaitPending carry no raw pending records on DurableAgentState; awaitingEvent carries wait proof.
    DurablePhase.ToolPending,
    DurablePhase.AwaitPending,
    -> null
}

private fun EnvironmentReachability.toLegacyOnlineOrNull(): Boolean? = when (this) {
    EnvironmentReachability.Online -> true
    EnvironmentReachability.Offline,
    EnvironmentReachability.Revoked,
    -> false
    EnvironmentReachability.Unknown -> null
}

private fun stepToNonPersonalWireInput(step: AgentStateStreamStep): AgentStateWireInput? = when (step) {
    is AgentStateStreamStep.ReadyEstablished -> AgentStateWireInput.Frame(
        AgentStateFrame.Snapshot(
            target = step.state.target,
            projection = step.state.projection,
            liveBaselineMode = step.liveBaselineMode,
        ),
    )
    is AgentStateStreamStep.Updated -> AgentStateWireInput.Frame(
        AgentStateFrame.Updated(
            target = step.state.target,
            durable = step.state.projection.durable,
            live = step.state.projection.live,
        ),
    )
    is AgentStateStreamStep.ChildrenInvalidated -> AgentStateWireInput.Frame(
        AgentStateFrame.ChildrenChanged(parentAgentId = step.parentAgentId),
    )
    is AgentStateStreamStep.Deleted -> AgentStateWireInput.Frame(
        AgentStateFrame.Deleted(target = step.state.target),
    )
    is AgentStateStreamStep.Closed -> AgentStateWireInput.EndOfStream
    is AgentStateStreamStep.KeepaliveIgnored,
    is AgentStateStreamStep.Rejected,
    -> null
}
