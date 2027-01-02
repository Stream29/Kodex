package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayScheduleEnvironmentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjectionTrigger
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRowActions
import io.github.stream29.kodex.app.sessioncatalog.contract.applyScheduleEnvironmentLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.createManualFoldPersistence
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun projectSchedulesCatalogState(
    projection: SchedulesWorkspaceProjection,
    collapsedSessions: Set<AgentId>,
    actionError: String?,
): SchedulesCatalogState {
    val selectedSchedules = selectSchedulesAscending(projection)
    val itemsByRoot = LinkedHashMap<AgentId, MutableList<ScheduleItem>>()
    val rootsByEnvironment = LinkedHashMap<String, LinkedHashSet<AgentId>>()

    for (schedule in selectedSchedules) {
        val rootEntity = projection.agents[schedule.rootAgentId]
            ?.takeIf { it.durable.identity.isRoot }
            ?: continue
        val environmentId = rootEntity.durable.cwd.environmentId
        itemsByRoot.getOrPut(schedule.rootAgentId) { ArrayList() }.add(schedule.toScheduleItem())
        rootsByEnvironment.getOrPut(environmentId) { LinkedHashSet() }.add(schedule.rootAgentId)
    }

    val activeRootProjections: List<AgentProjection> = projection.agents.values
        .mapNotNull { it.projection }
        .filter { it.identity.isRoot && it.live is LiveTurnState.Active }

    val allEnvironmentIds = LinkedHashSet<String>(rootsByEnvironment.size + projection.scheduleEnvironments.size)
    allEnvironmentIds.addAll(rootsByEnvironment.keys)
    allEnvironmentIds.addAll(projection.scheduleEnvironments.keys)

    val groups = allEnvironmentIds.sorted().mapNotNull { environmentId ->
        val rootIds = rootsByEnvironment[environmentId].orEmpty()
        val sessions = rootIds.mapNotNull { rootId ->
            val items = itemsByRoot[rootId]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val rootEntity = projection.agents[rootId] ?: return@mapNotNull null
            ScheduleSessionGroup(
                rootAgentId = rootId,
                expanded = rootId !in collapsedSessions,
                items = items,
                rootStatus = rootEntity.toScheduleRootStatus(),
            )
        }.sortedWith(ScheduleSessionKeysetOrder)

        val durableEnvAggregate = projection.scheduleEnvironments[environmentId]
        val (aggregate, aligned) = when {
            durableEnvAggregate != null && projection.aggregatesAligned -> {
                when (
                    val corrected = applyScheduleEnvironmentLiveCorrection(
                        environmentId = environmentId,
                        durableAggregate = durableEnvAggregate,
                        activeSet = activeRootProjections,
                        aligned = true,
                    )
                ) {
                    is AlignedAggregateResult.Exact -> {
                        if (corrected.value.distinctRootCount >= sessions.size.toLong()) {
                            corrected.value to true
                        } else {
                            deriveDistinctRootAggregateFromEntities(sessions, projection.agents) to false
                        }
                    }
                    is AlignedAggregateResult.Unaligned -> {
                        deriveDistinctRootAggregateFromEntities(sessions, projection.agents) to false
                    }
                }
            }
            sessions.isNotEmpty() -> {
                val allLiveConfirmed = sessions.all { session ->
                    projection.agents[session.rootAgentId]?.isLiveConfirmed == true
                }
                val fallbackAligned = projection.aggregatesAligned && durableEnvAggregate == null && allLiveConfirmed
                deriveDistinctRootAggregateFromEntities(sessions, projection.agents) to fallbackAligned
            }
            else -> null to false
        }

        val resolvedAggregate = aggregate ?: return@mapNotNull null
        if (sessions.isEmpty() && resolvedAggregate.distinctRootCount == 0L) {
            return@mapNotNull null
        }

        ScheduleEnvironmentGroup(
            environmentId = environmentId,
            sessions = sessions,
            aggregate = resolvedAggregate,
            aggregateAligned = aligned,
        )
    }

    return SchedulesCatalogState(
        groups = groups,
        loading = projection.loading,
        loadError = projection.loadError,
        actionError = actionError,
    )
}

public actual fun createProjectedSchedulesCatalogViewModel(
    scope: CoroutineScope,
    projection: StateFlow<SchedulesWorkspaceProjection>,
    mutations: SchedulesCatalogMutations,
    actions: SessionRowActions,
    initialFolds: SchedulesCatalogManualFolds?,
): SchedulesCatalogViewModel = ProjectedSchedulesCatalogViewModelImpl(scope, projection, mutations, actions, initialFolds)

private class ProjectedSchedulesCatalogViewModelImpl(
    scope: CoroutineScope,
    private val projection: StateFlow<SchedulesWorkspaceProjection>,
    private val mutations: SchedulesCatalogMutations,
    private val actions: SessionRowActions,
    initialFolds: SchedulesCatalogManualFolds? = null,
) : SchedulesCatalogViewModel {
    private data class Carrier(
        val projection: SchedulesWorkspaceProjection,
        val collapsedSessions: Set<AgentId>,
        val actionError: String?,
        val state: SchedulesCatalogState,
    )

    private val owner = Job(scope.coroutineContext[Job])
    private val commands = CoroutineScope(scope.coroutineContext + owner)
    private val actionMutex = Mutex()
    private val manualFolds = createManualFoldPersistence<SchedulesCatalogManualFolds>()
    override val localFoldsPersistence: StateFlow<SchedulesCatalogManualFolds?> = manualFolds.persistence

    private val carrier = MutableStateFlow(
        buildCarrier(
            projection = projection.value,
            collapsedSessions = initialFolds?.collapsedSessions.orEmpty(),
            actionError = null,
        ),
    )
    private val mutableState = MutableStateFlow(carrier.value.state)
    override val state: StateFlow<SchedulesCatalogState> = mutableState.asStateFlow()
    private val mutableEnvironments = MutableStateFlow(carrier.value.projection.environments)
    override val environments: StateFlow<List<EnvironmentDescriptor>> = mutableEnvironments.asStateFlow()

    init {
        commands.launch(start = CoroutineStart.UNDISPATCHED) {
            projection.collect { nextProjection ->
                updateCarrier { current ->
                    buildCarrier(nextProjection, current.collapsedSessions, current.actionError)
                }
            }
        }
    }

    private fun buildCarrier(
        projection: SchedulesWorkspaceProjection,
        collapsedSessions: Set<AgentId>,
        actionError: String?,
    ): Carrier = Carrier(
        projection = projection,
        collapsedSessions = collapsedSessions,
        actionError = actionError,
        state = projectSchedulesCatalogState(projection, collapsedSessions, actionError),
    )

    private fun updateCarrier(transform: (Carrier) -> Carrier): Carrier {
        val updated = carrier.updateAndGet(transform)
        val latest = carrier.value
        mutableEnvironments.value = latest.projection.environments
        mutableState.value = latest.state
        return updated
    }

    private fun member(id: AgentId): ScheduleSessionGroup? {
        owner.ensureActive()
        return state.value.groups.asSequence().flatMap { it.sessions }.find { it.rootAgentId == id }
    }

    override fun refresh() {
        if (owner.isActive) mutations.refresh()
    }

    override fun toggleSession(rootAgentId: AgentId) {
        val target = member(rootAgentId) ?: return
        val nextExpanded = !target.expanded
        manualFolds.recordManualEdit {
            val updated = updateCarrier { current ->
                val nextCollapsed = if (nextExpanded) {
                    current.collapsedSessions - rootAgentId
                } else {
                    current.collapsedSessions + rootAgentId
                }
                buildCarrier(current.projection, nextCollapsed, current.actionError)
            }
            SchedulesCatalogManualFolds(updated.collapsedSessions)
        }
    }

    override fun restoreManualFolds(folds: SchedulesCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!owner.isActive) return
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        updateCarrier { current ->
            buildCarrier(current.projection, folds.collapsedSessions, current.actionError)
        }
    }

    override suspend fun open(rootAgentId: AgentId) {
        if (member(rootAgentId) != null) actions.open(rootAgentId)
    }

    override suspend fun rename(rootAgentId: AgentId) {
        if (member(rootAgentId) != null) actions.rename(rootAgentId)
    }

    override suspend fun requestDelete(rootAgentId: AgentId) {
        if (member(rootAgentId) != null && carrier.value.projection.agents[rootAgentId]?.isIdleForDeletion == true) {
            actions.requestDelete(rootAgentId)
        }
    }

    override fun clearActionError() {
        updateCarrier { current ->
            if (current.actionError == null) current
            else buildCarrier(current.projection, current.collapsedSessions, null)
        }
    }

    override fun close() = owner.cancel()

    override fun submitScheduleMutation(
        rootAgentId: AgentId,
        scheduleId: Long,
        mutation: ScheduleMutation,
    ): Deferred<String?> = commands.async {
        actionMutex.withLock {
            clearActionError()
            val verb = if (mutation is ScheduleMutation.Edit) "update" else "delete"
            val diagnostic = try {
                if (member(rootAgentId)?.items.orEmpty().none { it.scheduleId == scheduleId }) {
                    error("Schedule #$scheduleId no longer exists under session #${rootAgentId.value}.")
                }
                when (mutation) {
                    is ScheduleMutation.Edit -> mutations.update(scheduleId, mutation)
                    ScheduleMutation.Delete -> mutations.delete(scheduleId)
                }
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                "Could not $verb schedule #$scheduleId: ${describeFrontendFailure(failure)}"
            }
            updateCarrier { current ->
                buildCarrier(current.projection, current.collapsedSessions, diagnostic)
            }
            diagnostic
        }
    }
}

private val ScheduleSessionKeysetOrder: Comparator<ScheduleSessionGroup> =
    compareBy<ScheduleSessionGroup> { it.items.first().scheduleId }.thenBy { it.rootAgentId.value }

private fun selectSchedulesAscending(projection: SchedulesWorkspaceProjection): List<ScheduleProjection> {
    val orderedIds = projection.orderedScheduleIds
    val uniqueById = LinkedHashMap<Long, ScheduleProjection>()
    if (orderedIds != null) {
        for (scheduleId in orderedIds) {
            val schedule = projection.schedules[scheduleId] ?: continue
            uniqueById[schedule.scheduleId] = schedule
        }
    } else {
        for (schedule in projection.schedules.values) {
            uniqueById[schedule.scheduleId] = schedule
        }
    }
    return uniqueById.values.sortedBy { it.scheduleId }
}

private fun ScheduleProjection.toScheduleItem(): ScheduleItem {
    val cronText = when (val spec = trigger) {
        is ScheduleProjectionTrigger.OneShot -> null
        is ScheduleProjectionTrigger.Cron -> formatZonedCron(spec.zoneId, spec.cron)
    }
    val triggerInstant = when (val spec = trigger) {
        is ScheduleProjectionTrigger.OneShot -> nextRunAt ?: spec.triggerAt
        is ScheduleProjectionTrigger.Cron -> nextRunAt
    }
    return ScheduleItem(
        scheduleId = scheduleId,
        description = description,
        message = message,
        cron = cronText,
        nextTriggerAt = triggerInstant,
        enabled = enabled,
        deadLetterError = deadLetterError,
        version = version,
    )
}

private fun ProjectedScheduleAgent.toScheduleRootStatus(): ScheduleRootStatus = ScheduleRootStatus(
    running = live?.let { it is LiveTurnState.Active },
    awaitingEvent = durable.awaitingEvent,
    hasError = durable.hasError,
    awaitingUserReply = durable.identity.isRoot && durable.hasPendingAsk,
    liveConfirmed = isLiveConfirmed,
)

private fun deriveDistinctRootAggregateFromEntities(
    sessions: List<ScheduleSessionGroup>,
    agents: Map<AgentId, ProjectedScheduleAgent>,
): DisplayScheduleEnvironmentAggregate {
    val seenRoots = HashSet<AgentId>(sessions.size)
    var runningCount = 0L
    var durableAwaitCount = 0L
    var durableErrorCount = 0L

    for (session in sessions) {
        if (!seenRoots.add(session.rootAgentId)) continue
        val entity = agents[session.rootAgentId] ?: continue
        val isAwait = entity.durable.awaitingEvent
        val isError = !isAwait && entity.durable.hasError
        val isRunning = isAwait || entity.live is LiveTurnState.Active
        if (isAwait) durableAwaitCount++
        if (isError) durableErrorCount++
        if (isRunning) runningCount++
    }

    return DisplayScheduleEnvironmentAggregate(
        distinctRootCount = seenRoots.size.toLong(),
        runningCount = runningCount,
        durableAwaitCount = durableAwaitCount,
        durableErrorCount = durableErrorCount,
    )
}
