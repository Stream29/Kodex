package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionGroup
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class SubagentsSidebarViewModelImpl(
    private val scope: CoroutineScope,
    private val catalog: SubagentsCatalogPort,
    private val selectedTab: () -> AgentTabViewModel?,
    private val changeCompletion: suspend (AgentId, AgentCompletionOutcome?) -> Unit,
    private val navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
    private val refreshWindow: Duration = DefaultSubagentsRefreshWindow,
) : SubagentsSidebarViewModel {
    private val mutableState = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Closed)
    override val state = mutableState.asStateFlow()
    override val environments = catalog.observeEnvironments()
    private var visible = false
    private var observed: Observation? = null
    private val queryState = MutableStateFlow(SubagentsQuery(idleLimit = 20))
    private val query: SubagentsQuery get() = queryState.value
    private var queryGeneration = 0L
    override val includeCompleted = queryState.map { it.includeCompleted }.distinctUntilChanged()
    private var collapsedEnvironments = emptySet<TaskEnvironmentKey>()
    private var lastSuccess: Snapshot? = null

    private data class Snapshot(
        val query: SubagentsQuery,
        val revision: Long?,
        val ready: SubagentsSidebarState.Ready,
    )

    private fun cached(tab: AgentTabViewModel): Snapshot? =
        lastSuccess?.takeIf { it.ready.agentId == tab.agentId && it.query == query }

    private class Observation(val tab: AgentTabViewModel) {
        var subscription: Job? = null
        var readWorker: ReadWorker? = null
        var connection = 0L
        var revision: Long? = null
    }

    private class ReadWorker(
        val query: SubagentsQuery,
        val queryGeneration: Long,
        val connection: Long,
        val job: Job,
        val scheduler: TrailingRefreshScheduler,
    ) {
        fun close() {
            scheduler.close()
            job.cancel()
        }
    }

    override fun setVisible(visible: Boolean) {
        if (this.visible == visible) return
        this.visible = visible
        selectionChanged()
    }

    fun selectionChanged() {
        val tab = if (visible) selectedTab() else null
        if (tab != null && observed?.tab === tab) return
        val old = observed
        observed = null
        old?.subscription?.cancel()
        old?.let(::discardReadWorker)
        if (tab == null) {
            mutableState.value = if (visible) SubagentsSidebarState.Draft else SubagentsSidebarState.Closed
            return
        }
        val next = Observation(tab)
        observed = next
        mutableState.value = cached(tab)?.ready?.copy(collapsedEnvironments = collapsedEnvironments)
            ?: SubagentsSidebarState.Loading
        observeCatalog(next)
    }

    private fun observeCatalog(observation: Observation) {
        val connection = observation.connection
        // Collect any hot replay synchronously. A cold subscription suspends without delaying G106.
        observation.subscription = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                catalog.changes().collect { event ->
                    if (!isCurrent(observation)) return@collect
                    when (event) {
                        is SubagentsCatalogEvent.Refresh -> onRefreshSignal(observation, event.revision)
                        SubagentsCatalogEvent.Disconnected -> disconnect(observation)
                        is SubagentsCatalogEvent.Interrupted -> disconnect(observation, event.cause)
                    }
                }
                disconnect(observation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                disconnect(observation, failure)
            }
        }
        if (isCurrent(observation) && observation.connection == connection && observation.revision == null) {
            startReadWorker(observation)
        }
    }

    private fun onRefreshSignal(observation: Observation, revision: Long) {
        if (observation.revision == revision) return
        observation.revision = revision
        val worker = observation.readWorker
        if (worker != null && isCurrentWorker(observation, worker)) {
            worker.scheduler.requestRefresh()
        } else if (cached(observation.tab)?.revision != revision || failure() != null) {
            startReadWorker(observation)
        }
    }

    private fun disconnect(observation: Observation, cause: Throwable? = null) {
        if (!isCurrent(observation)) return
        observation.connection++
        observation.revision = null
        discardReadWorker(observation)
        // A clean end must not overwrite an interruption already reported by this subscription.
        if (cause == null && failure()?.cause != null) return
        publishFailure(SubagentsSidebarState.Failed(
            if (cause == null) "Subagent updates disconnected." else "Subagent updates interrupted: ${describeFrontendFailure(cause)}",
            cause,
        ))
    }

    private fun discardReadWorker(observation: Observation) {
        observation.readWorker?.close()
        observation.readWorker = null
    }

    private fun failure() = when (val shown = state.value) {
        is SubagentsSidebarState.Failed -> shown
        is SubagentsSidebarState.Ready -> shown.failure
        else -> null
    }

    private fun publishFailure(failure: SubagentsSidebarState.Failed) {
        val ready = state.value as? SubagentsSidebarState.Ready
        mutableState.value = ready?.copy(failure = failure) ?: failure
    }

    private fun isCurrent(observation: Observation): Boolean =
        observed === observation && selectedTab() === observation.tab

    private fun isCurrentWorker(observation: Observation, worker: ReadWorker): Boolean =
        isCurrent(observation) &&
            observation.readWorker === worker &&
            observation.connection == worker.connection &&
            queryGeneration == worker.queryGeneration &&
            query == worker.query

    private fun startReadWorker(observation: Observation) {
        discardReadWorker(observation)
        if (state.value !is SubagentsSidebarState.Ready) mutableState.value = SubagentsSidebarState.Loading
        val requested = query
        val generation = queryGeneration
        val connection = observation.connection
        val workerJob = Job(scope.coroutineContext[Job])
        val workerScope = CoroutineScope(scope.coroutineContext + workerJob)
        lateinit var worker: ReadWorker
        val scheduler = createTrailingRefreshScheduler(
            scope = workerScope,
            window = refreshWindow,
            initialActive = true,
            initialDirty = false,
        ) {
            if (!isCurrentWorker(observation, worker)) return@createTrailingRefreshScheduler
            // A frame arriving during G106 must remain dirty until the trailing read covers it.
            val covered = observation.revision
            val result = try {
                catalog.listSubagents(observation.tab.agentId, requested).sidebarState(observation.tab.agentId, requested)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (isCurrentWorker(observation, worker)) {
                    publishFailure(
                        SubagentsSidebarState.Failed("Could not load subagents: ${describeFrontendFailure(failure)}", failure),
                    )
                }
                return@createTrailingRefreshScheduler
            }
            currentCoroutineContext().ensureActive()
            if (isCurrentWorker(observation, worker)) {
                lastSuccess = Snapshot(requested, covered, result)
                mutableState.value = result.copy(collapsedEnvironments = collapsedEnvironments)
            }
        }
        worker = ReadWorker(
            query = requested,
            queryGeneration = generation,
            connection = connection,
            job = workerJob,
            scheduler = scheduler,
        )
        observation.readWorker = worker
        scheduler.requestRefresh()
    }

    override fun retry() {
        val current = observed ?: return
        if (!isCurrent(current) || failure() == null) return
        if (current.subscription?.isActive == true) {
            val worker = current.readWorker
            if (worker != null && isCurrentWorker(current, worker)) {
                if (state.value !is SubagentsSidebarState.Ready) mutableState.value = SubagentsSidebarState.Loading
                worker.scheduler.requestImmediateRefresh()
            } else {
                startReadWorker(current)
            }
        } else {
            if (state.value !is SubagentsSidebarState.Ready) mutableState.value = SubagentsSidebarState.Loading
            observeCatalog(current)
        }
    }

    override fun setIncludeCompleted(enabled: Boolean) = updateQuery(query.copy(includeCompleted = enabled))
    override fun showMoreIdle() = updateQuery(query.copy(idleLimit = (query.idleLimit ?: 20).coerceAtMost(Int.MAX_VALUE - 25) + 25))
    override fun showLessIdle() = updateQuery(query.copy(idleLimit = 20))

    private fun updateQuery(next: SubagentsQuery) {
        if (query == next) return
        queryGeneration++
        queryState.value = next
        updateReady { it.copy(includeCompleted = next.includeCompleted, idleLimit = next.idleLimit ?: 20) }
        val current = observed?.takeIf(::isCurrent) ?: return
        startReadWorker(current)
    }

    override fun toggleEnvironment(key: TaskEnvironmentKey) {
        collapsedEnvironments =
            if (key in collapsedEnvironments) collapsedEnvironments - key else collapsedEnvironments + key
        updateReady { it.copy(collapsedEnvironments = collapsedEnvironments) }
    }

    private inline fun updateReady(transform: (SubagentsSidebarState.Ready) -> SubagentsSidebarState.Ready) {
        val ready = state.value as? SubagentsSidebarState.Ready ?: return
        mutableState.value = transform(ready)
    }

    override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
        val current = observed ?: return false
        if (state.value !== from || current.tab.agentId != from.agentId || target == from.agentId) return false
        val connection = current.connection
        val returning = from.parent?.rootAgentId == target
        if (!returning && from.visibleRow(target) == null) return false
        val relation = if (returning) from.agentId to target else target to from.agentId
        return navigate(current.tab, target, relation) {
            val latest = state.value as? SubagentsSidebarState.Ready
            isCurrent(current) && current.connection == connection && latest?.agentId == from.agentId &&
                if (returning) latest.parent?.rootAgentId == target else latest.visibleRow(target) != null
        }
    }

    override suspend fun setCompletion(
        from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?,
    ) {
        val current = observed ?: return
        if (!isCurrent(current) || state.value !== from) return
        val row = from.visibleRow(target) ?: return
        if (!row.isChild || (row.completion == null) != (outcome != null)) return
        changeCompletion(target, outcome)
    }
}

private val DefaultSubagentsRefreshWindow: Duration = 250.milliseconds

private fun SubagentsSidebarState.Ready.visibleRow(target: AgentId): SessionCatalogRow? =
    groups.asSequence().flatMap { group ->
        group.rows.asSequence().filter { TaskEnvironmentKey(group.status, it.environmentId) !in collapsedEnvironments }
    }.firstOrNull { it.rootAgentId == target }

internal fun SubagentsSnapshot.sidebarState(agentId: AgentId, query: SubagentsQuery): SubagentsSidebarState.Ready {
    val siblings = children.filter { it.parentAgentId == agentId && it.agentId != agentId }
        .sortedWith(compareByDescending<SubagentSummary> { it.updatedAt }.thenByDescending { it.agentId.value })
    val nameCounts = siblings.groupingBy { it.title() }.eachCount()
    val byStatus = siblings.groupBy { it.status }
    val groups = TaskSessionStatus.entries.map { status ->
        TaskSessionGroup(status, byStatus[status].orEmpty().map { child ->
            val title = child.title()
            child.toRow(if (nameCounts.getValue(title) > 1) "$title #${child.agentId.value}" else title)
        })
    }
    return SubagentsSidebarState.Ready(
        agentId = agentId,
        parent = parent?.takeUnless { it.agentId == agentId }?.let { it.toRow(it.title()) },
        groups = groups,
        includeCompleted = query.includeCompleted,
        idleLimit = query.idleLimit ?: 20,
        hiddenIdleCount = hiddenIdleCount,
        selectedSessionLifecycle = selectedSessionLifecycle,
    )
}

private fun SubagentSummary.title(): String = name?.takeIf(String::isNotBlank)
    ?: if (parentAgentId == null) "Session ${agentId.value}" else "Agent #${agentId.value}"

private fun SubagentSummary.toRow(title: String) = SessionCatalogRow(
    rootAgentId = agentId,
    name = title,
    cwd = cwd.path.takeIf(String::isNotBlank),
    environmentId = cwd.environmentId,
    lifecycle = null,
    running = running,
    hasPendingAsk = hasPendingAsk,
    awaitingEvent = awaitingEvent,
    hasError = hasError,
    offline = !online,
    updatedAt = updatedAt,
    createdAt = createdAt,
    runnerKind = when (providerConfig) {
        is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
        is AgentProviderConfig.Gemini -> SessionRunnerKind.Gemini
        is AgentProviderConfig.Responses -> SessionRunnerKind.Responses
    },
    clientConfigId = (providerConfig as? AgentProviderConfig.Acp)?.clientConfigId,
    completion = state.completion,
    isChild = parentAgentId != null,
)
