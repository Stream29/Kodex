package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.applySubagentParentLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.summary
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerAgentObservationEvent
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerObservationTermination
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerSubagentsSource
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsHistorySlice
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsProjectionSource
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsWorkspaceProjection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ProjectedSubagentEntity
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsObservationMode
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState.Ready
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.canResumeSubagent
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.orderLegacySubagentSummaries
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.pageControls
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.partitionPersonalDirectSubagents
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.visibleNormalizedSubagents
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.visibleSubagents
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * Unified projected Subagents sidebar controller cleanly separating:
 * - **Personal mode (§6.3)**: direct binding to [PersonalSubagentsProjectionSource] without a second
 *   observation loop, deriving `required = AwaitPending ∪ Active` (`agentId ASC`) + historical
 *   direct children (`activityAt DESC NULLS LAST, agentId DESC`) and live-corrected parent totals.
 * - **Manager mode (§4.5)**: strictly isolated `G106` bounded snapshots + `A72` target observation,
 *   never touching personal `ActiveSet`, `H_agent`, cursors, or summaries, preserving in-flight
 *   invalidation follow-up obligations across both success and failure, and immediately clearing
 *   display on revocation/deletion without personal fallback.
 */
internal class ProjectedSubagentsSidebarViewModel(
    scope: CoroutineScope,
    private val selectedTab: StateFlow<AgentTabViewModel?>,
    private val personalSource: PersonalSubagentsProjectionSource?,
    private val managerSource: ManagerSubagentsSource?,
    private val modeForTab: (AgentTabViewModel) -> SubagentsObservationMode,
    private val resumeAgent: suspend (AgentId) -> Unit,
    private val navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
) : SubagentsSidebarViewModel {

    private class ActiveHandle(
        val tab: AgentTabViewModel,
        val mode: SubagentsObservationMode,
        val tabBindingToken: Long,
        val queryBindingToken: Long,
        val ready: Ready,
        @Volatile var valid: Boolean = true,
    )

    private class ManagerSession(
        val tab: AgentTabViewModel,
        val tabBindingToken: Long,
        val binding: AgentStateTargetBinding,
        val sessionJob: Job,
        val snapshotTriggers: Channel<Unit> = Channel(Channel.CONFLATED),
    ) {
        @Volatile var streamState: AgentStateStreamState = AgentStateStreamState.AwaitingSnapshot(binding)
        @Volatile var a72Ready: Boolean = false
        @Volatile var terminated: ManagerObservationTermination? = null
        @Volatile var queryVersion: Long = 0L
        val invalidationSeq: MutableStateFlow<Long> = MutableStateFlow(1L)
        @Volatile var coveredInvalidationSeq: Long = 0L

        val hasPendingInvalidation: Boolean
            get() = invalidationSeq.value != coveredInvalidationSeq

        fun markInvalidated() {
            invalidationSeq.update { it + 1L }
            snapshotTriggers.trySend(Unit)
        }

        fun close() {
            snapshotTriggers.close()
            sessionJob.cancel()
        }
    }

    private val owner = Job(scope.coroutineContext[Job])
    private val vmScope = CoroutineScope(scope.coroutineContext + owner)
    private val mutableState = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Closed)
    override val state: StateFlow<SubagentsSidebarState> = mutableState.asStateFlow()
    private val mutableEnvironments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    override val environments: Flow<List<EnvironmentDescriptor>> = mutableEnvironments.asStateFlow()
    private val mutableQuery = MutableStateFlow(SubagentsQuery())
    override val queryState: StateFlow<SubagentsQuery> = mutableQuery.asStateFlow()

    @Volatile private var visible: Boolean = false
    @Volatile private var currentTab: AgentTabViewModel? = null
    @Volatile private var currentMode: SubagentsObservationMode? = null
    @Volatile private var tabBindingToken: Long = 0L
    @Volatile private var queryBindingToken: Long = 0L
    @Volatile private var activeHandle: ActiveHandle? = null
    private var activeObserverJob: Job? = null
    private var activeManagerSession: ManagerSession? = null

    init {
        owner.invokeOnCompletion { teardownActiveBinding(nextState = SubagentsSidebarState.Closed) }
        vmScope.launch(start = CoroutineStart.UNDISPATCHED) {
            selectedTab.collect { tab ->
                reconcileSelection(tab = tab, forceRebind = false)
            }
        }
    }

    override fun setVisible(visible: Boolean) {
        val changed = this.visible != visible
        this.visible = visible
        if (changed) {
            reconcileSelection(tab = selectedTab.value, forceRebind = true)
        }
    }

    override fun retry() {
        if (!visible || !owner.isActive) return
        val tab = currentTab?.takeIf { it === selectedTab.value } ?: return
        val mode = currentMode ?: return
        val query = queryState.value
        when (mode) {
            SubagentsObservationMode.Personal -> {
                val source = personalSource ?: return
                source.onRetry(tab.agentId, query)
                applyPersonalProjection(tab, tabBindingToken, queryBindingToken, query, source.projection.value)
            }
            SubagentsObservationMode.Manager -> {
                val session = activeManagerSession?.takeIf { it.tabBindingToken == tabBindingToken } ?: return
                // §4.5: Never resurrect a revoked/deleted target or fall back to personal workspace state.
                if (session.terminated != null) return
                if (!session.a72Ready) {
                    val mSource = managerSource ?: return
                    startManagerSession(tab, tabBindingToken, mSource)
                } else {
                    session.markInvalidated()
                }
            }
        }
    }

    override fun setIncludeCompleted(enabled: Boolean) {
        if (enabled != queryState.value.includeCompleted) {
            updateQuery(SubagentsQuery(includeCompleted = enabled))
        }
    }

    override fun showMoreCompleted() {
        val currentQuery = queryState.value
        if ((state.value as? Ready)?.pageControls(currentQuery)?.showMoreCount == null) return
        updateQuery(currentQuery.copy(completedLimit = currentQuery.completedLimit.coerceAtMost(Int.MAX_VALUE - 25) + 25))
    }

    override fun showLessCompleted() {
        val currentQuery = queryState.value
        if ((state.value as? Ready)?.pageControls(currentQuery)?.showLess == true) {
            updateQuery(SubagentsQuery(includeCompleted = true))
        }
    }

    private fun updateQuery(next: SubagentsQuery) {
        if (queryState.value == next) return
        val tab = currentTab?.takeIf { visible && it === selectedTab.value } ?: run {
            mutableQuery.value = next
            return
        }
        val mode = currentMode ?: return
        mutableQuery.value = next
        queryBindingToken++
        activeHandle?.valid = false
        when (mode) {
            SubagentsObservationMode.Personal -> {
                val source = personalSource ?: return
                source.onDemandChanged(tab.agentId, next)
                applyPersonalProjection(tab, tabBindingToken, queryBindingToken, next, source.projection.value)
            }
            SubagentsObservationMode.Manager -> {
                val session = activeManagerSession?.takeIf { it.tabBindingToken == tabBindingToken } ?: return
                if (session.terminated != null) return
                session.queryVersion++
                session.markInvalidated()
            }
        }
    }

    override fun current(from: Ready, target: AgentId): Boolean = resolveVisibleTarget(from, target) != null

    override suspend fun activate(from: Ready, target: AgentId): Boolean {
        val handle = activeHandle ?: return false
        fun valid(): Boolean = activeHandle === handle && current(from, target)
        if (!valid()) return false
        return navigate(handle.tab, target, target to from.agentId, ::valid)
    }

    override suspend fun resume(from: Ready, target: AgentId) {
        if (!from.allowResume) return
        val targetInfo = resolveVisibleTarget(from, target) ?: return
        if (targetInfo.canResume) {
            resumeAgent(target)
        }
    }

    private data class VisibleTarget(val agentId: AgentId, val canResume: Boolean)

    private fun resolveVisibleTarget(from: Ready, target: AgentId): VisibleTarget? {
        val handle = activeHandle ?: return null
        if (handle.ready !== from ||
            !handle.valid ||
            handle.tabBindingToken != tabBindingToken ||
            handle.queryBindingToken != queryBindingToken ||
            !visible ||
            selectedTab.value !== handle.tab ||
            state.value !== from ||
            handle.tab.agentId != from.agentId
        ) {
            return null
        }
        return when (from.mode) {
            SubagentsObservationMode.Personal -> {
                val projection = personalSource?.projection?.value ?: return null
                if (!projection.connected || from.agentId in projection.deletedAgentIds) return null
                val entity = from.visibleNormalizedSubagents(queryState.value)
                    .firstOrNull { it.agentId == target }
                    ?: return null
                VisibleTarget(agentId = entity.agentId, canResume = from.allowResume && entity.canResumeSubagent)
            }
            SubagentsObservationMode.Manager -> {
                val session = activeManagerSession?.takeIf { it.tabBindingToken == handle.tabBindingToken }
                    ?: return null
                if (session.terminated != null || !session.a72Ready) return null
                val summary = from.visibleSubagents(queryState.value) { id -> from.isolatedSummaries?.get(id) }
                    .firstOrNull { it.agentId == target }
                    ?: return null
                VisibleTarget(agentId = summary.agentId, canResume = from.allowResume && summary.canResumeSubagent)
            }
        }
    }

    private fun reconcileSelection(tab: AgentTabViewModel?, forceRebind: Boolean) {
        val nextMode = if (visible && tab != null) modeForTab(tab) else null
        if (!forceRebind && currentTab === tab && currentMode == nextMode) return

        val previousMode = currentMode
        teardownActiveBinding(
            nextState = when {
                !visible -> SubagentsSidebarState.Closed
                tab == null -> SubagentsSidebarState.Draft
                else -> SubagentsSidebarState.Loading
            },
        )
        currentTab = tab
        currentMode = nextMode
        val preservedQuery = SubagentsQuery(includeCompleted = queryState.value.includeCompleted)
        mutableQuery.value = preservedQuery
        if (previousMode == SubagentsObservationMode.Personal) {
            personalSource?.onDemandChanged?.invoke(null, preservedQuery)
        }

        if (!visible || tab == null || !owner.isActive) return
        val binding = tabBindingToken

        when (nextMode) {
            SubagentsObservationMode.Personal -> {
                val source = personalSource
                if (source == null) {
                    mutableState.value = SubagentsSidebarState.Failed(
                        "Personal workspace projection source is unavailable.",
                    )
                    return
                }
                startPersonalObservation(tab, binding, source)
            }
            SubagentsObservationMode.Manager -> {
                val source = managerSource
                if (source == null) {
                    mutableEnvironments.value = emptyList()
                    mutableState.value = SubagentsSidebarState.Failed(
                        message = "Manager cross-owner observation source is unavailable.",
                        termination = ManagerObservationTermination.TargetRevoked,
                    )
                    return
                }
                startManagerSession(tab, binding, source)
            }
            null -> Unit
        }
    }

    private fun teardownActiveBinding(nextState: SubagentsSidebarState) {
        tabBindingToken++
        queryBindingToken++
        activeHandle?.valid = false
        activeHandle = null
        activeObserverJob?.cancel()
        activeObserverJob = null
        activeManagerSession?.close()
        activeManagerSession = null
        mutableState.value = nextState
    }

    // -------------------------------------------------------------------------
    // Personal Normalized Workspace Projection Mode (§6.3, zero dual observation)
    // -------------------------------------------------------------------------

    private fun startPersonalObservation(
        tab: AgentTabViewModel,
        binding: Long,
        source: PersonalSubagentsProjectionSource,
    ) {
        source.onDemandChanged(tab.agentId, queryState.value)
        applyPersonalProjection(tab, binding, queryBindingToken, queryState.value, source.projection.value)
        activeObserverJob = vmScope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.projection.collect { projection ->
                if (!visible || binding != tabBindingToken || selectedTab.value !== tab) return@collect
                applyPersonalProjection(tab, binding, queryBindingToken, queryState.value, projection)
            }
        }
    }

    private fun applyPersonalProjection(
        tab: AgentTabViewModel,
        binding: Long,
        queryToken: Long,
        query: SubagentsQuery,
        projection: PersonalSubagentsWorkspaceProjection,
    ) {
        if (!visible || binding != tabBindingToken || selectedTab.value !== tab) return
        mutableEnvironments.value = projection.environments
        val parentId = tab.agentId

        if (parentId in projection.deletedAgentIds) {
            activeHandle?.valid = false
            activeHandle = null
            mutableState.value = SubagentsSidebarState.Failed("Parent agent #${parentId.value} was deleted.")
            return
        }

        val historySlice = projection.historyByParent[parentId]
        val effectiveFailure = projection.failure ?: historySlice?.failure
        if (projection.loading && parentId !in projection.agents && projection.agents.isEmpty()) {
            activeHandle?.valid = false
            activeHandle = null
            mutableState.value = effectiveFailure ?: SubagentsSidebarState.Loading
            return
        }

        val partition = partitionPersonalDirectSubagents(
            parentAgentId = parentId,
            entities = projection.agents.values,
            historyChildIds = historySlice?.loadedChildIds,
            activeAgents = projection.activeAgents,
        )

        val historyLimit = if (query.includeCompleted) query.completedLimit.coerceAtLeast(0) else 0
        val displayedHistory = if (historyLimit > 0) partition.history.take(historyLimit) else emptyList()
        val orderedEntities = ArrayList<ProjectedSubagentEntity>(partition.required.size + displayedHistory.size).apply {
            addAll(partition.required)
            addAll(displayedHistory)
        }
        val childIds = orderedEntities.map { it.agentId }
        val isolatedChildren = LinkedHashMap<AgentId, ProjectedSubagentEntity>(orderedEntities.size).apply {
            for (entity in orderedEntities) put(entity.agentId, entity)
        }

        val displayParentAggregate = resolvePersonalParentAggregate(parentId, projection)
        val hiddenCompletedCount = computePersonalHiddenCompletedCount(
            query = query,
            displayedHistoryCount = displayedHistory.size,
            loadedHistoryCount = partition.history.size,
            displayAggregate = displayParentAggregate,
            historySlice = historySlice,
        )

        val selectedCwd = projection.agents[parentId]?.durable?.cwd
        val refreshing = projection.loading || (query.includeCompleted && historySlice?.loading == true)
        val streamValid = projection.connected && effectiveFailure == null

        val previous = activeHandle
        if (previous != null &&
            previous.valid == streamValid &&
            previous.mode == SubagentsObservationMode.Personal &&
            previous.tab === tab &&
            previous.tabBindingToken == binding &&
            previous.queryBindingToken == queryToken &&
            previous.ready.matchesPersonalProjection(
                agentId = parentId,
                childIds = childIds,
                selectedCwd = selectedCwd,
                query = query,
                hiddenCompletedCount = hiddenCompletedCount,
                refreshing = refreshing,
                failure = effectiveFailure,
                isolatedChildren = isolatedChildren,
                parentAggregate = displayParentAggregate,
            )
        ) {
            return
        }

        val ready = Ready(
            agentId = parentId,
            childIds = childIds,
            selectedCwd = selectedCwd,
            query = query,
            hiddenCompletedCount = hiddenCompletedCount,
            refreshing = refreshing,
            failure = effectiveFailure,
            mode = SubagentsObservationMode.Personal,
            allowResume = true,
            isolatedChildren = isolatedChildren,
            parentAggregate = displayParentAggregate,
        )
        activeHandle = ActiveHandle(
            tab = tab,
            mode = SubagentsObservationMode.Personal,
            tabBindingToken = binding,
            queryBindingToken = queryToken,
            ready = ready,
            valid = streamValid,
        )
        mutableState.value = ready
    }

    private fun resolvePersonalParentAggregate(
        parentId: AgentId,
        projection: PersonalSubagentsWorkspaceProjection,
    ): DisplaySubagentParentAggregate? {
        if (!projection.aggregatesAligned) return null
        val durableAggregate = projection.subagentParents[parentId] ?: return null
        return when (
            val corrected = applySubagentParentLiveCorrection(
                parentAgentId = parentId,
                durableAggregate = durableAggregate,
                activeSet = projection.activeAgents,
                aligned = true,
            )
        ) {
            is AlignedAggregateResult.Exact -> corrected.value
            is AlignedAggregateResult.Unaligned -> null
        }
    }

    private fun computePersonalHiddenCompletedCount(
        query: SubagentsQuery,
        displayedHistoryCount: Int,
        loadedHistoryCount: Int,
        displayAggregate: DisplaySubagentParentAggregate?,
        historySlice: PersonalSubagentsHistorySlice?,
    ): Int {
        if (!query.includeCompleted) return 0
        if (displayAggregate != null) {
            val totalHistorical = (displayAggregate.childCount - displayAggregate.runningCount).coerceAtLeast(0L)
            return (totalHistorical - displayedHistoryCount.toLong())
                .coerceAtLeast(0L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }
        val extraLoaded = (loadedHistoryCount - displayedHistoryCount).coerceAtLeast(0)
        val knownHidden = historySlice?.knownHiddenCount?.coerceAtLeast(0) ?: 0
        return maxOf(extraLoaded, knownHidden)
    }

    // -------------------------------------------------------------------------
    // Manager Cross-Owner Isolated G106 + A72 Bounded Recovery Mode (§4.5)
    // -------------------------------------------------------------------------

    private fun startManagerSession(
        tab: AgentTabViewModel,
        binding: Long,
        source: ManagerSubagentsSource,
    ) {
        activeManagerSession?.close()
        activeManagerSession = null
        activeObserverJob?.cancel()
        activeObserverJob = null
        activeHandle?.valid = false
        activeHandle = null
        mutableEnvironments.value = emptyList()
        mutableState.value = SubagentsSidebarState.Loading

        val targetBinding = AgentStateTargetBinding(
            targetAgentId = tab.agentId,
            expectedIdentity = source.expectedIdentity(tab.agentId),
        )
        val sessionJob = Job(owner)
        val sessionScope = CoroutineScope(vmScope.coroutineContext + sessionJob)
        val session = ManagerSession(
            tab = tab,
            tabBindingToken = binding,
            binding = targetBinding,
            sessionJob = sessionJob,
        )
        activeManagerSession = session

        // Strictly isolated manager environment inventory (never mixed with personal projection).
        sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.environments.collect { inventory ->
                if (!session.isLive()) return@collect
                mutableEnvironments.value = inventory
            }
        }

        // Single serialized bounded G106 worker coroutine honoring §4.5 in-flight invalidation obligations.
        sessionScope.launch {
            runManagerSnapshotWorker(session, source)
        }

        // Target-scoped A72 observation stream reduced strictly through reduceAgentStateWireInput.
        sessionScope.launch {
            try {
                source.observeTarget(targetBinding).collect { event ->
                    if (!session.isLive()) return@collect
                    handleManagerEvent(session, event)
                }
                if (session.isLive() && session.terminated == null) {
                    handleManagerDisconnected(
                        session = session,
                        message = "Observation stream for target #${tab.agentId.value} closed.",
                        cause = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!session.isLive()) return@launch
                val terminalReason = classifyManagerFailureTermination(failure)
                if (terminalReason != null) {
                    terminateManagerSession(session, terminalReason, failure.message)
                } else {
                    handleManagerDisconnected(
                        session = session,
                        message = "Observation stream for target #${tab.agentId.value} failed: ${describeFrontendFailure(failure)}",
                        cause = failure,
                    )
                }
            }
        }
    }

    private fun ManagerSession.isLive(): Boolean =
        visible &&
            owner.isActive &&
            terminated == null &&
            activeManagerSession === this &&
            tabBindingToken == this@ProjectedSubagentsSidebarViewModel.tabBindingToken &&
            selectedTab.value === tab

    private fun handleManagerEvent(
        session: ManagerSession,
        event: ManagerAgentObservationEvent,
    ) {
        when (event) {
            is ManagerAgentObservationEvent.Terminated -> {
                terminateManagerSession(session, event.reason, event.message)
            }
            is ManagerAgentObservationEvent.Disconnected -> {
                handleManagerDisconnected(
                    session = session,
                    message = event.message ?: "Observation stream for target #${session.tab.agentId.value} disconnected.",
                    cause = event.cause,
                )
            }
            is ManagerAgentObservationEvent.Wire -> {
                when (val step = reduceAgentStateWireInput(session.streamState, event.input)) {
                    is AgentStateStreamStep.ReadyEstablished -> {
                        session.streamState = step.state
                        session.a72Ready = true
                        if (session.hasPendingInvalidation) {
                            session.snapshotTriggers.trySend(Unit)
                        } else if (activeHandle == null) {
                            session.markInvalidated()
                        }
                    }
                    is AgentStateStreamStep.Updated -> {
                        session.streamState = step.state
                        refreshManagerSelectedCwd(session, step.state.projection.durable.cwd)
                    }
                    is AgentStateStreamStep.ChildrenInvalidated -> {
                        session.streamState = step.state
                        if (step.parentAgentId == session.tab.agentId) {
                            // §4.5: Atomic sequence bump guarantees in-flight G106 sees invalidation.
                            session.markInvalidated()
                        }
                    }
                    is AgentStateStreamStep.Deleted -> {
                        session.streamState = step.state
                        terminateManagerSession(
                            session = session,
                            reason = ManagerObservationTermination.TargetDeleted,
                            detail = "Target agent #${session.tab.agentId.value} was deleted.",
                        )
                    }
                    is AgentStateStreamStep.KeepaliveIgnored -> {
                        session.streamState = step.state
                    }
                    is AgentStateStreamStep.Closed -> {
                        session.streamState = step.state
                        if (step.afterTargetDeleted) {
                            terminateManagerSession(
                                session = session,
                                reason = ManagerObservationTermination.TargetDeleted,
                                detail = "Target agent #${session.tab.agentId.value} was deleted.",
                            )
                        } else {
                            handleManagerDisconnected(
                                session = session,
                                message = "Observation stream for target #${session.tab.agentId.value} closed.",
                                cause = null,
                            )
                        }
                    }
                    is AgentStateStreamStep.Rejected -> {
                        when (val reason = step.reason) {
                            is AgentStateFrameRejection.FrameAfterTargetDeleted -> {
                                terminateManagerSession(
                                    session = session,
                                    reason = ManagerObservationTermination.TargetDeleted,
                                    detail = "Target agent #${session.tab.agentId.value} was deleted.",
                                )
                            }
                            is AgentStateFrameRejection.TargetAgentIdMismatch,
                            is AgentStateFrameRejection.TargetIdentityMismatch,
                            -> {
                                terminateManagerSession(
                                    session = session,
                                    reason = ManagerObservationTermination.TargetRevoked,
                                    detail = "Target identity verification failed for #${session.tab.agentId.value}.",
                                )
                            }
                            AgentStateFrameRejection.KeepaliveBeforeSnapshot,
                            AgentStateFrameRejection.EmptyReadyBeforeSnapshot,
                            AgentStateFrameRejection.UnexpectedEmptyReady,
                            AgentStateFrameRejection.ZeroFrameEofBeforeSnapshot,
                            is AgentStateFrameRejection.NonSnapshotFirstFrame,
                            is AgentStateFrameRejection.ProjectionRejected,
                            -> {
                                handleManagerDisconnected(
                                    session = session,
                                    message = "Invalid observation frame for target #${session.tab.agentId.value}: $reason",
                                    cause = null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun runManagerSnapshotWorker(
        session: ManagerSession,
        source: ManagerSubagentsSource,
    ) {
        while (true) {
            val trigger = session.snapshotTriggers.receiveCatching()
            if (trigger.isClosed) break
            var followUps = 0
            while (session.isLive() && session.a72Ready && session.hasPendingInvalidation) {
                val observedInvalidationSeq = session.invalidationSeq.value
                val startedQueryVersion = session.queryVersion
                val requestedQuery = queryState.value
                val requestQueryToken = queryBindingToken
                beginManagerRefresh(session, requestedQuery, requestQueryToken)

                val snapshot = try {
                    source.readSnapshot(session.tab.agentId, requestedQuery)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!session.isLive()) return
                    val terminalReason = classifyManagerFailureTermination(failure)
                    if (terminalReason != null) {
                        terminateManagerSession(session, terminalReason, failure.message)
                        return
                    }
                    // §4.5: Failure MUST NOT advance coveredInvalidationSeq; recovery obligation remains pending.
                    publishManagerTransientFailure(session, requestQueryToken, failure)
                    break
                }

                currentCoroutineContext().ensureActive()
                if (!session.isLive()) return
                if (session.queryVersion != startedQueryVersion || queryState.value != requestedQuery) {
                    // Superseded query: discard stale response and loop to cover latest query with fresh budget.
                    followUps = 0
                    continue
                }

                val dirtyDuringFlight = session.invalidationSeq.value != observedInvalidationSeq
                val willFollowUp = dirtyDuringFlight && followUps < source.maxInFlightInvalidationRereads
                publishManagerSnapshot(
                    session = session,
                    query = requestedQuery,
                    queryToken = requestQueryToken,
                    snapshot = snapshot,
                    allowResume = source.allowResume,
                    refreshing = willFollowUp,
                )

                // Mark only the sequence verified before this successful G106 read as covered.
                session.coveredInvalidationSeq = observedInvalidationSeq

                if (!dirtyDuringFlight) {
                    break
                }
                if (!willFollowUp) {
                    // Bounded burst cap reached; coveredInvalidationSeq < invalidationSeq preserves pending obligation.
                    break
                }
                followUps++
            }
        }
    }

    private fun beginManagerRefresh(
        session: ManagerSession,
        query: SubagentsQuery,
        queryToken: Long,
    ) {
        if (!session.isLive()) return
        val previous = activeHandle?.takeIf {
            it.mode == SubagentsObservationMode.Manager && it.tabBindingToken == session.tabBindingToken
        }
        if (previous == null) {
            mutableState.value = SubagentsSidebarState.Loading
            return
        }
        if (previous.ready.refreshing && previous.ready.failure == null && previous.queryBindingToken == queryToken) {
            return
        }
        val refreshingReady = Ready(
            agentId = previous.ready.agentId,
            childIds = previous.ready.childIds,
            selectedCwd = previous.ready.selectedCwd,
            query = previous.ready.query,
            hiddenCompletedCount = previous.ready.hiddenCompletedCount,
            refreshing = true,
            failure = null,
            mode = SubagentsObservationMode.Manager,
            allowResume = previous.ready.allowResume,
            isolatedSummaries = previous.ready.isolatedSummaries,
        )
        activeHandle = ActiveHandle(
            tab = session.tab,
            mode = SubagentsObservationMode.Manager,
            tabBindingToken = session.tabBindingToken,
            queryBindingToken = queryToken,
            ready = refreshingReady,
            valid = previous.valid && previous.ready.query == query,
        )
        mutableState.value = refreshingReady
    }

    private fun publishManagerSnapshot(
        session: ManagerSession,
        query: SubagentsQuery,
        queryToken: Long,
        snapshot: SubagentsSnapshot,
        allowResume: Boolean,
        refreshing: Boolean,
    ) {
        if (!session.isLive()) return
        val parentId = session.tab.agentId
        val orderedSummaries = orderLegacySubagentSummaries(
            parentAgentId = parentId,
            summaries = snapshot.children.map { it.summary() },
        )
        val isolatedSummaries = LinkedHashMap<AgentId, AgentSummary>(orderedSummaries.size).apply {
            for (summary in orderedSummaries) put(summary.agentId, summary)
        }
        val nextChildIds = orderedSummaries.map { it.agentId }
        val nextHidden = if (query.includeCompleted) snapshot.hiddenCompletedCount.coerceAtLeast(0) else 0
        val selectedCwd = (session.streamState as? AgentStateStreamState.Ready)?.projection?.durable?.cwd
            ?: snapshot.selectedCwd

        val previous = activeHandle
        if (previous != null &&
            previous.valid &&
            previous.mode == SubagentsObservationMode.Manager &&
            previous.tabBindingToken == session.tabBindingToken &&
            previous.queryBindingToken == queryToken &&
            previous.ready.agentId == parentId &&
            previous.ready.childIds == nextChildIds &&
            previous.ready.selectedCwd == selectedCwd &&
            previous.ready.query == query &&
            previous.ready.hiddenCompletedCount == nextHidden &&
            previous.ready.refreshing == refreshing &&
            previous.ready.failure == null &&
            previous.ready.allowResume == allowResume &&
            previous.ready.isolatedSummaries == isolatedSummaries
        ) {
            return
        }

        val ready = Ready(
            agentId = parentId,
            childIds = nextChildIds,
            selectedCwd = selectedCwd,
            query = query,
            hiddenCompletedCount = nextHidden,
            refreshing = refreshing,
            failure = null,
            mode = SubagentsObservationMode.Manager,
            allowResume = allowResume,
            isolatedSummaries = isolatedSummaries,
        )
        activeHandle = ActiveHandle(
            tab = session.tab,
            mode = SubagentsObservationMode.Manager,
            tabBindingToken = session.tabBindingToken,
            queryBindingToken = queryToken,
            ready = ready,
            valid = session.a72Ready && session.terminated == null,
        )
        mutableState.value = ready
    }

    private fun refreshManagerSelectedCwd(session: ManagerSession, newCwd: AgentCwd) {
        if (!session.isLive()) return
        val previous = activeHandle?.takeIf {
            it.mode == SubagentsObservationMode.Manager && it.tabBindingToken == session.tabBindingToken
        } ?: return
        if (previous.ready.selectedCwd == newCwd) return
        val updated = Ready(
            agentId = previous.ready.agentId,
            childIds = previous.ready.childIds,
            selectedCwd = newCwd,
            query = previous.ready.query,
            hiddenCompletedCount = previous.ready.hiddenCompletedCount,
            refreshing = previous.ready.refreshing,
            failure = previous.ready.failure,
            mode = SubagentsObservationMode.Manager,
            allowResume = previous.ready.allowResume,
            isolatedSummaries = previous.ready.isolatedSummaries,
        )
        activeHandle = ActiveHandle(
            tab = previous.tab,
            mode = SubagentsObservationMode.Manager,
            tabBindingToken = previous.tabBindingToken,
            queryBindingToken = previous.queryBindingToken,
            ready = updated,
            valid = previous.valid,
        )
        mutableState.value = updated
    }

    private fun publishManagerTransientFailure(
        session: ManagerSession,
        queryToken: Long,
        failure: Throwable,
    ) {
        if (!session.isLive()) return
        val error = SubagentsSidebarState.Failed(
            message = "Could not load subagents: ${describeFrontendFailure(failure)}",
            cause = failure,
        )
        activeHandle?.valid = false
        val previous = activeHandle?.takeIf {
            it.mode == SubagentsObservationMode.Manager && it.tabBindingToken == session.tabBindingToken
        }
        if (previous == null) {
            mutableState.value = error
            return
        }
        val degraded = Ready(
            agentId = previous.ready.agentId,
            childIds = previous.ready.childIds,
            selectedCwd = previous.ready.selectedCwd,
            query = previous.ready.query,
            hiddenCompletedCount = previous.ready.hiddenCompletedCount,
            refreshing = false,
            failure = error,
            mode = SubagentsObservationMode.Manager,
            allowResume = previous.ready.allowResume,
            isolatedSummaries = previous.ready.isolatedSummaries,
        )
        activeHandle = ActiveHandle(
            tab = session.tab,
            mode = SubagentsObservationMode.Manager,
            tabBindingToken = session.tabBindingToken,
            queryBindingToken = queryToken,
            ready = degraded,
            valid = false,
        )
        mutableState.value = degraded
    }

    private fun handleManagerDisconnected(
        session: ManagerSession,
        message: String,
        cause: Throwable?,
    ) {
        if (!session.isLive()) return
        session.a72Ready = false
        val priorProjection = (session.streamState as? AgentStateStreamState.Ready)?.projection
        val pinnedBinding = if (priorProjection != null && session.binding.expectedIdentity == null) {
            session.binding.copy(expectedIdentity = priorProjection.identity)
        } else {
            session.binding
        }
        session.streamState = AgentStateStreamState.AwaitingSnapshot(
            binding = pinnedBinding,
            priorProjection = priorProjection,
        )
        session.markInvalidated()
        activeHandle?.valid = false
        val error = SubagentsSidebarState.Failed(message = message, cause = cause)
        val previous = activeHandle?.takeIf {
            it.mode == SubagentsObservationMode.Manager && it.tabBindingToken == session.tabBindingToken
        }
        if (previous == null) {
            mutableState.value = error
            return
        }
        val degraded = Ready(
            agentId = previous.ready.agentId,
            childIds = previous.ready.childIds,
            selectedCwd = previous.ready.selectedCwd,
            query = previous.ready.query,
            hiddenCompletedCount = previous.ready.hiddenCompletedCount,
            refreshing = false,
            failure = error,
            mode = SubagentsObservationMode.Manager,
            allowResume = previous.ready.allowResume,
            isolatedSummaries = previous.ready.isolatedSummaries,
        )
        activeHandle = ActiveHandle(
            tab = session.tab,
            mode = SubagentsObservationMode.Manager,
            tabBindingToken = session.tabBindingToken,
            queryBindingToken = previous.queryBindingToken,
            ready = degraded,
            valid = false,
        )
        mutableState.value = degraded
    }

    /**
     * Immediate §4.5 eviction on revocation, caller change, owner deletion, or target deletion:
     * cancels A72 + G106 jobs, invalidates all handles, drops buffered manager rows, and never
     * degrades or falls back into personal workspace state.
     */
    private fun terminateManagerSession(
        session: ManagerSession,
        reason: ManagerObservationTermination,
        detail: String?,
    ) {
        if (session.terminated != null) return
        session.terminated = reason
        session.a72Ready = false
        session.close()
        activeHandle?.valid = false
        activeHandle = null
        if (activeManagerSession === session && session.tabBindingToken == tabBindingToken && visible) {
            mutableState.value = SubagentsSidebarState.Failed(
                message = formatManagerTerminationMessage(session.tab.agentId, reason, detail),
                termination = reason,
            )
        }
    }
}

private fun Ready.matchesPersonalProjection(
    agentId: AgentId,
    childIds: List<AgentId>,
    selectedCwd: AgentCwd?,
    query: SubagentsQuery,
    hiddenCompletedCount: Int,
    refreshing: Boolean,
    failure: SubagentsSidebarState.Failed?,
    isolatedChildren: Map<AgentId, ProjectedSubagentEntity>,
    parentAggregate: DisplaySubagentParentAggregate?,
): Boolean =
    this.agentId == agentId &&
        this.childIds == childIds &&
        this.selectedCwd == selectedCwd &&
        this.query == query &&
        this.hiddenCompletedCount == hiddenCompletedCount &&
        this.refreshing == refreshing &&
        this.failure == failure &&
        this.isolatedChildren == isolatedChildren &&
        this.parentAggregate == parentAggregate

private fun classifyManagerFailureTermination(failure: Throwable): ManagerObservationTermination? {
    val code = when (failure) {
        is BusinessCallException -> failure.reportedError?.code
        is BusinessRejected -> failure.code
        is GlobalOperationRejected -> failure.code
        else -> null
    } ?: return null
    return when (code) {
        BusinessErrorCode.UNAUTHENTICATED -> ManagerObservationTermination.CallerChanged
        BusinessErrorCode.FORBIDDEN,
        BusinessErrorCode.FORBIDDEN_SCOPE,
        -> ManagerObservationTermination.TargetRevoked
        BusinessErrorCode.AGENT_NOT_FOUND,
        BusinessErrorCode.SESSION_NOT_FOUND,
        BusinessErrorCode.NOT_FOUND,
        -> ManagerObservationTermination.TargetDeleted
        else -> null
    }
}

private fun formatManagerTerminationMessage(
    targetAgentId: AgentId,
    reason: ManagerObservationTermination,
    detail: String?,
): String = detail?.takeIf(String::isNotBlank) ?: when (reason) {
    ManagerObservationTermination.TargetRevoked ->
        "Access to agent #${targetAgentId.value} was revoked."
    ManagerObservationTermination.CallerChanged ->
        "Session principal changed; cleared cross-owner view for agent #${targetAgentId.value}."
    ManagerObservationTermination.OwnerDeleting ->
        "Owner of agent #${targetAgentId.value} is being deleted."
    ManagerObservationTermination.TargetDeleted ->
        "Target agent #${targetAgentId.value} was deleted."
}
