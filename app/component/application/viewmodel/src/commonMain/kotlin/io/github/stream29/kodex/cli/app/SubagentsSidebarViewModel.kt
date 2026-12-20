package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.time.Duration.Companion.milliseconds

internal class SubagentsSidebarViewModelImpl(
    scope: CoroutineScope,
    private val catalog: SubagentReads,
    private val store: AgentSummaryStore,
    private val selectedTab: () -> AgentTabViewModel?,
    private val resumeAgent: suspend (AgentId) -> Unit,
    private val navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
    initialFolds: SubagentsSidebarManualFolds? = null,
) : SubagentsSidebarViewModel {
    private val mutableState = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Closed)
    override val state = mutableState.asStateFlow()
    override val environments = catalog.environments
    private var visible = false
    private val queryState = MutableStateFlow(SubagentsQuery(idleLimit = 20))
    private val query get() = queryState.value
    override val includeCompleted = queryState.map { it.includeCompleted }.distinctUntilChanged()
    private var collapsedEnvironments: Set<TaskEnvironmentKey> = initialFolds?.collapsedEnvironments.orEmpty()
    private var foldsTouchedByUser: Boolean = false
    private val mutableLocalFoldsPersistence = MutableStateFlow<SubagentsSidebarManualFolds?>(null)
    override val localFoldsPersistence = mutableLocalFoldsPersistence.asStateFlow()
    private class Request(val tab: AgentTabViewModel, val query: SubagentsQuery)
    private val active = MutableStateFlow<Request?>(null)
    private data class Snapshot(val query: SubagentsQuery, val revision: Long?, val ready: SubagentsSidebarState.Ready)
    private var lastSuccess: Snapshot? = null
    private var connection = 0L
    private var retrying = false
    private val slot = observeQuery(scope, active, catalog.changes, 250.milliseconds, onFailure = { request, failure ->
        if (active.value === request) {
            connection++
            val error = SubagentsSidebarState.Failed("Could not load subagents: ${describeFrontendFailure(failure)}", failure)
            mutableState.value = (state.value as? SubagentsSidebarState.Ready)?.copy(failure = error) ?: error
        }
    }) { request, _, _: Unit? ->
        val revision = catalog.changes.replayCache.lastOrNull()
        val id = request.tab.agentId
        val cached = lastSuccess
        if (!retrying && revision != null && cached != null && cached.revision == revision && cached.ready.agentId == id &&
            cached.query == request.query && state.value is SubagentsSidebarState.Ready
        ) return@observeQuery
        retrying = false
        store.beginRead().use { read ->
            val result = catalog.list(id, request.query)
            currentCoroutineContext().ensureActive()
            if (active.value !== request || selectedTab() !== request.tab) return@use
            val children = result.children.filter { it.parentAgentId == id && it.agentId != id }
                .sortedWith(compareByDescending<SubagentSummary> { it.updatedAt }.thenByDescending { it.agentId.value })
            val accepted = read.subagents(this, result.copy(children = children))
            val shown = children.filter { it.agentId in accepted }
            val names = shown.groupingBy { it.name }.eachCount()
            val ready = SubagentsSidebarState.Ready(
                agentId = id, parentId = result.parent?.agentId?.takeIf { it != id && it in accepted },
                groups = shown.groupBy({ it.status }, { it.agentId }),
                suffixes = shown.filter { !it.name.isNullOrBlank() && names.getValue(it.name) > 1 }
                    .associate { it.agentId to " #${it.agentId.value}" },
                includeCompleted = query.includeCompleted, idleLimit = query.idleLimit ?: 20,
                hiddenIdleCount = result.hiddenIdleCount, collapsedEnvironments = collapsedEnvironments,
            )
            lastSuccess = Snapshot(request.query, revision, ready)
            mutableState.value = ready
        }
    }

    init { scope.coroutineContext[Job]?.invokeOnCompletion { store.releaseCatalog(this) } }

    override fun setVisible(visible: Boolean) {
        this.visible = visible
        selectionChanged()
    }

    fun selectionChanged() {
        val tab = if (visible) selectedTab() else null
        if (tab != null && active.value?.tab === tab) return
        connection++
        val cached = lastSuccess?.takeIf { it.ready.agentId == tab?.agentId && it.query == query }
        mutableState.value = when {
            !visible -> SubagentsSidebarState.Closed
            tab == null -> SubagentsSidebarState.Draft
            else -> cached?.ready?.copy(collapsedEnvironments = collapsedEnvironments) ?: SubagentsSidebarState.Loading
        }
        active.value = tab?.let { Request(it, query) }
    }

    override fun retry() {
        if (active.value == null) return
        retrying = true
        if (state.value is SubagentsSidebarState.Failed) mutableState.value = SubagentsSidebarState.Loading
        slot.retry()
    }

    override fun setIncludeCompleted(enabled: Boolean) = updateQuery(query.copy(includeCompleted = enabled))
    override fun showMoreIdle() = updateQuery(query.copy(idleLimit = (query.idleLimit ?: 20).coerceAtMost(Int.MAX_VALUE - 25) + 25))
    override fun showLessIdle() = updateQuery(query.copy(idleLimit = 20))

    private fun updateQuery(next: SubagentsQuery) {
        if (query == next) return
        queryState.value = next
        updateReady { it.copy(includeCompleted = next.includeCompleted, idleLimit = next.idleLimit ?: 20) }
        active.value?.let { active.value = Request(it.tab, next) }
    }

    override fun toggleEnvironment(key: TaskEnvironmentKey) {
        foldsTouchedByUser = true
        collapsedEnvironments =
            if (key in collapsedEnvironments) collapsedEnvironments - key else collapsedEnvironments + key
        lastSuccess = lastSuccess?.let { it.copy(ready = it.ready.copy(collapsedEnvironments = collapsedEnvironments)) }
        updateReady { it.copy(collapsedEnvironments = collapsedEnvironments) }
        mutableLocalFoldsPersistence.value = SubagentsSidebarManualFolds(collapsedEnvironments)
    }

    override fun restoreManualFolds(folds: SubagentsSidebarManualFolds, onlyIfUntouched: Boolean) {
        if (onlyIfUntouched && foldsTouchedByUser) return
        collapsedEnvironments = folds.collapsedEnvironments
        lastSuccess = lastSuccess?.let { it.copy(ready = it.ready.copy(collapsedEnvironments = collapsedEnvironments)) }
        updateReady { it.copy(collapsedEnvironments = collapsedEnvironments) }
    }

    private inline fun updateReady(transform: (SubagentsSidebarState.Ready) -> SubagentsSidebarState.Ready) {
        val ready = state.value as? SubagentsSidebarState.Ready ?: return
        mutableState.value = transform(ready)
    }

    override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
        val current = active.value ?: return false
        if (selectedTab() !== current.tab || state.value !== from || current.tab.agentId != from.agentId || target == from.agentId) return false
        val generation = connection
        val revision = catalog.changes.replayCache.lastOrNull()
        val returning = from.parentId == target
        if (!returning && from.visibleRow(target) == null) return false
        val relation = if (returning) from.agentId to target else target to from.agentId
        return navigate(current.tab, target, relation) {
            val latest = state.value as? SubagentsSidebarState.Ready
            catalog.changes.replayCache.lastOrNull() == revision &&
                active.value === current && selectedTab() === current.tab && generation == connection && latest?.agentId == from.agentId &&
                if (returning) latest.parentId == target else latest.visibleRow(target) != null
        }
    }

    override suspend fun resume(from: SubagentsSidebarState.Ready, target: AgentId) {
        val current = active.value ?: return
        if (selectedTab() !== current.tab || state.value !== from) return
        val row = from.visibleRow(target) ?: return
        if (row.parentAgentId?.value != from.agentId || row.durablePosition?.completion == null || row.running != false) return
        resumeAgent(target)
    }

    private fun SubagentsSidebarState.Ready.visibleRow(target: AgentId): AgentSummary? {
        val row = store.summaries.value[target] ?: return null
        return row.takeIf { groups.any { (status, ids) ->
            target in ids && TaskEnvironmentKey(status, row.environmentId.orEmpty()) !in collapsedEnvironments
        } }
    }
}
