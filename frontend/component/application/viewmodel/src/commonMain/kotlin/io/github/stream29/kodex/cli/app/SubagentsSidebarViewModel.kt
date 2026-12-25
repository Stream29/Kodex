package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState.Ready
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration.Companion.milliseconds

private const val MaxSummaryRereads = 2

internal class SubagentsSidebarViewModelImpl(
    scope: CoroutineScope,
    private val catalog: SubagentReads,
    private val store: AgentSummaryStore,
    private val selectedTab: () -> AgentTabViewModel?,
    private val resumeAgent: suspend (AgentId) -> Unit,
    private val navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
) : SubagentsSidebarViewModel {
    private val mutableState = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Closed)
    override val state = mutableState.asStateFlow()
    override val environments = catalog.environments
    private val mutableQuery = MutableStateFlow(SubagentsQuery())
    override val queryState = mutableQuery.asStateFlow()
    private val query get() = queryState.value
    private var visible = false
    private var selection: AgentTabViewModel? = null
    private var connection = 0L
    private var retrying = false
    private class Request(val tab: AgentTabViewModel, val query: SubagentsQuery)
    private val active = MutableStateFlow<Request?>(null)
    private class Snapshot(val request: Request, val revision: Long, val ready: Ready)
    private var lastSuccess: Snapshot? = null
    private val revision get() = catalog.changes.replayCache.lastOrNull()
    private class Source(val request: Request, val generation: Long, val revision: Long?, val ready: Ready)
    private var source: Source? = null

    private fun publish(request: Request, page: Ready, observed: Long?) {
        source = Source(request, connection, observed, page)
        mutableState.value = page
    }

    private val slot = observeQuery<Request, Unit>(
        scope, active, catalog.changes, 250.milliseconds,
        onFailure = { request, failure ->
            if (failure !is CancellationException && request.isCurrent()) {
                lastSuccess = null
                connection++
                val error = SubagentsSidebarState.Failed(
                    "Could not load subagents: ${describeFrontendFailure(failure)}", failure,
                )
                val previous = source
                if (previous == null) mutableState.value = error
                else publish(request, previous.ready.withRefresh(error), previous.revision)
            }
        },
    ) { request, _, _ ->
        if (!request.isCurrent()) return@observeQuery
        val started = revision
        val cached = lastSuccess
        if (!retrying && cached != null && cached.revision == started &&
            cached.request.tab === request.tab && cached.request.query == request.query &&
            store.holdsCatalogSummaries(this, cached.ready.childIds)
        ) {
            // Never revive an old menu handle after a filter round trip.
            if (state.value !== cached.ready) {
                val restored = cached.ready.withRefresh(refreshing = false)
                lastSuccess = Snapshot(request, cached.revision, restored)
                publish(request, restored, started)
            }
            return@observeQuery
        }
        retrying = false
        beginRefresh(request)
        val id = request.tab.agentId
        repeat(MaxSummaryRereads + 1) {
            currentCoroutineContext().ensureActive()
            if (!request.isCurrent()) return@observeQuery
            val observed = revision
            store.beginRead().use { read ->
                val result = catalog.list(id, request.query)
                currentCoroutineContext().ensureActive()
                if (!request.isCurrent()) return@observeQuery
                val children = result.children.filter { it.parentAgentId == id && it.agentId != id }
                    .distinctBy { it.agentId }
                val complete = read.commitPage(this, children.map { it.summary() })
                if (!request.isCurrent()) return@observeQuery
                if (!complete) return@use
                val ready = Ready(
                    agentId = id,
                    childIds = children.map { it.agentId },
                    selectedCwd = result.selectedCwd,
                    query = request.query,
                    hiddenCompletedCount = if (request.query.includeCompleted) result.hiddenCompletedCount else 0,
                )
                lastSuccess = observed?.let { Snapshot(request, it, ready) }
                publish(request, ready, observed)
                return@observeQuery
            }
        }
        error("Subagent summaries changed during every read.")
    }

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { setVisible(false) }
    }

    private fun Request.isCurrent(): Boolean =
        active.value === this && visible && selectedTab() === tab && this.query == queryState.value

    override fun setVisible(visible: Boolean) {
        val changed = this.visible != visible
        this.visible = visible
        selectionChanged(changed)
    }

    fun selectionChanged(mountChanged: Boolean = false) {
        val tab = selectedTab()
        if (!mountChanged && selection === tab) return
        selection = tab
        connection++
        active.value = null
        source = null
        lastSuccess = null
        retrying = false
        mutableState.value = when {
            !visible -> SubagentsSidebarState.Closed
            tab == null -> SubagentsSidebarState.Draft
            else -> SubagentsSidebarState.Loading
        }
        mutableQuery.value = SubagentsQuery(includeCompleted = query.includeCompleted)
        store.releaseCatalog(this)
        if (visible && tab != null) active.value = Request(tab, query)
    }

    private fun Ready.withRefresh(
        error: SubagentsSidebarState.Failed? = null,
        refreshing: Boolean = error == null,
    ) = Ready(agentId, childIds, selectedCwd, this.query, hiddenCompletedCount, refreshing, error)

    private fun beginRefresh(request: Request) {
        val previous = source
        if (previous == null) mutableState.value = SubagentsSidebarState.Loading
        else if (!previous.ready.refreshing || previous.request !== request) {
            publish(request, previous.ready.withRefresh(), previous.revision)
        }
    }

    override fun retry() {
        val request = active.value?.takeIf { it.isCurrent() } ?: return
        retrying = true
        beginRefresh(request)
        slot.retry()
    }

    override fun setIncludeCompleted(enabled: Boolean) {
        if (enabled != query.includeCompleted) updateQuery(SubagentsQuery(includeCompleted = enabled))
    }

    override fun showMoreCompleted() {
        if ((state.value as? Ready)?.pageControls(query)?.showMoreCount == null) return
        updateQuery(query.copy(completedLimit = query.completedLimit.coerceAtMost(Int.MAX_VALUE - 25) + 25))
    }

    override fun showLessCompleted() {
        if ((state.value as? Ready)?.pageControls(query)?.showLess == true) {
            updateQuery(SubagentsQuery(includeCompleted = true))
        }
    }

    private fun updateQuery(next: SubagentsQuery) {
        if (query == next) return
        mutableQuery.value = next
        retrying = false
        val request = Request(active.value?.tab ?: return, next)
        beginRefresh(request)
        active.value = request
    }

    override fun current(from: Ready, target: AgentId): Boolean = visibleRow(from, target) != null

    private fun visibleRow(from: Ready, target: AgentId): AgentSummary? {
        val origin = source ?: return null
        val request = origin.request
        if (origin.ready !== from || origin.generation != connection || origin.revision != revision ||
            !request.isCurrent() || state.value !== from || request.tab.agentId != from.agentId ||
            !store.holdsCatalogSummaries(this, listOf(target))
        ) return null
        return from.visibleSubagents(request.query, store.summaries.value::get).firstOrNull { it.agentId == target }
    }

    override suspend fun activate(from: Ready, target: AgentId): Boolean {
        val request = active.value ?: return false
        fun valid() = active.value === request && current(from, target)
        if (!valid()) return false
        return navigate(request.tab, target, target to from.agentId, ::valid)
    }

    override suspend fun resume(from: Ready, target: AgentId) {
        if (visibleRow(from, target)?.canResumeSubagent == true) resumeAgent(target)
    }
}
