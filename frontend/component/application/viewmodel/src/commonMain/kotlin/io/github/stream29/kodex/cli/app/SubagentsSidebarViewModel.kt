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
    private var bindingToken = 0L
    private var retrying = false
    private var sawReadyGen = 0L
    private var disconnectedSinceLastPublish = false
    private class Request(val tab: AgentTabViewModel, val query: SubagentsQuery, val bindingToken: Long)
    private val active = MutableStateFlow<Request?>(null)
    private class Snapshot(val request: Request, val revision: Long, val ready: Ready)
    private var lastSuccess: Snapshot? = null
    private val revision get() = catalog.changes.replayCache.lastOrNull()
    private class Source(
        val request: Request,
        val bindingToken: Long,
        val revision: Long?,
        val ready: Ready,
        val connectionGen: Long = 0L,
        var valid: Boolean = true,
    )
    private var source: Source? = null

    private fun checkConnectionHealth(): Pair<Long, Boolean> {
        val scoped = catalog.invalidations ?: return 0L to true
        val (gen, isReady) = scoped.currentReadiness()
        if (isReady) {
            if (sawReadyGen >= 1L && gen > sawReadyGen) {
                disconnectedSinceLastPublish = true
                source?.valid = false
            }
            if (gen > sawReadyGen) sawReadyGen = gen
        } else if (sawReadyGen >= 1L) {
            disconnectedSinceLastPublish = true
            source?.valid = false
        }
        return gen to isReady
    }

    private fun publish(request: Request, page: Ready, observed: Long?, connectionGen: Long = 0L, valid: Boolean = true) {
        source = Source(request, request.bindingToken, observed, page, connectionGen, valid)
        mutableState.value = page
    }

    private val slot = catalog.invalidations?.let { scopedSource ->
        observeScopedQuery<Request, Unit>(
            scope = scope,
            query = active,
            source = scopedSource,
            scopeOf = { CatalogScope.Subagents(it.tab.agentId) },
            trailingWindow = 250.milliseconds,
            onFailure = ::handleFailure,
        ) { request, _, _, isCalibrationOnly ->
            loadSubagents(request, scoped = true, isCalibrationOnly = isCalibrationOnly)
        }
    } ?: observeQuery<Request, Unit>(
        scope, active, catalog.changes, 250.milliseconds,
        onFailure = ::handleFailure,
    ) { request, _, _ ->
        loadSubagents(request, scoped = false, isCalibrationOnly = false)
    }

    private fun handleFailure(request: Request, failure: Throwable) {
        if (failure !is CancellationException && request.isCurrent()) {
            lastSuccess = null
            // True invalidation: do not resurrect the old handle on a later equal calibration.
            source?.valid = false
            val error = SubagentsSidebarState.Failed(
                "Could not load subagents: ${describeFrontendFailure(failure)}", failure,
            )
            val previous = source
            if (previous == null) mutableState.value = error
            else publish(request, previous.ready.withRefresh(error), previous.revision, previous.connectionGen, valid = false)
        }
    }

    private suspend fun loadSubagents(request: Request, scoped: Boolean, isCalibrationOnly: Boolean) {
        if (!request.isCurrent()) return
        val started = if (scoped) null else revision
        val cached = if (scoped) null else lastSuccess
        if (!scoped && !retrying && cached != null && cached.revision == started &&
            cached.request.tab === request.tab && cached.request.query == request.query &&
            store.holdsCatalogSummaries(this, cached.ready.childIds)
        ) {
            // Never revive an old menu handle after a filter round trip.
            if (state.value !== cached.ready) {
                val restored = cached.ready.withRefresh(refreshing = false)
                lastSuccess = Snapshot(request, cached.revision, restored)
                publish(request, restored, started)
            }
            return
        }
        val (currentGen, _) = checkConnectionHealth()
        val previous = source
        val sameStablePage = !retrying && !disconnectedSinceLastPublish && previous != null &&
            previous.valid &&
            previous.bindingToken == request.bindingToken &&
            previous.request.tab === request.tab &&
            previous.request.query == request.query &&
            previous.ready.failure == null &&
            !previous.ready.refreshing &&
            store.holdsCatalogSummaries(this, previous.ready.childIds)
        val wasRetrying = retrying
        retrying = false
        // Background refresh/calibration on the same accepted page keeps Ready, controls and open menus intact.
        if (!sameStablePage) {
            beginRefresh(request)
        }
        val id = request.tab.agentId
        repeat(MaxSummaryRereads + 1) {
            currentCoroutineContext().ensureActive()
            if (!request.isCurrent()) return
            val observed = if (scoped) null else revision
            val (readGen, _) = checkConnectionHealth()
            store.beginRead().use { read ->
                val result = catalog.list(id, request.query)
                currentCoroutineContext().ensureActive()
                if (!request.isCurrent()) return
                val children = result.children.filter { it.parentAgentId == id && it.agentId != id }
                    .distinctBy { it.agentId }
                val complete = read.commitPage(this, children.map { it.summary() })
                if (!request.isCurrent()) return
                if (!complete) return@use
                val (afterGen, afterReady) = checkConnectionHealth()
                val nextChildIds = children.map { it.agentId }
                val nextHidden = if (request.query.includeCompleted) result.hiddenCompletedCount else 0
                if (scoped && !wasRetrying && !disconnectedSinceLastPublish && sameStablePage &&
                    previous.valid && afterGen == readGen && afterReady &&
                    previous.ready.agentId == id &&
                    previous.ready.childIds == nextChildIds &&
                    previous.ready.selectedCwd == result.selectedCwd &&
                    previous.ready.query == request.query &&
                    previous.ready.hiddenCompletedCount == nextHidden
                ) {
                    // Preserve exact Ready instance & open menu handle when page structure is unchanged.
                    // Summary values (including updatedAt live sort) are already updated in summary store.
                    return
                }
                val ready = Ready(
                    agentId = id,
                    childIds = nextChildIds,
                    selectedCwd = result.selectedCwd,
                    query = request.query,
                    hiddenCompletedCount = nextHidden,
                )
                val streamHealthy = !scoped || afterReady || sawReadyGen < 1L
                disconnectedSinceLastPublish = !streamHealthy
                lastSuccess = observed?.let { Snapshot(request, it, ready) }
                publish(
                    request,
                    ready,
                    observed,
                    connectionGen = maxOf(currentGen, afterGen),
                    valid = streamHealthy,
                )
                return
            }
        }
        error("Subagent summaries changed during every read.")
    }

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { setVisible(false) }
    }

    private fun Request.isCurrent(): Boolean =
        active.value === this && bindingToken == this@SubagentsSidebarViewModelImpl.bindingToken &&
            visible && selectedTab() === tab && this.query == queryState.value

    override fun setVisible(visible: Boolean) {
        val changed = this.visible != visible
        this.visible = visible
        selectionChanged(changed)
    }

    fun selectionChanged(mountChanged: Boolean = false) {
        val tab = selectedTab()
        if (!mountChanged && selection === tab) return
        selection = tab
        bindingToken++
        active.value = null
        source?.valid = false
        source = null
        lastSuccess = null
        retrying = false
        disconnectedSinceLastPublish = false
        mutableState.value = when {
            !visible -> SubagentsSidebarState.Closed
            tab == null -> SubagentsSidebarState.Draft
            else -> SubagentsSidebarState.Loading
        }
        mutableQuery.value = SubagentsQuery(includeCompleted = query.includeCompleted)
        store.releaseCatalog(this)
        if (visible && tab != null) active.value = Request(tab, query, bindingToken)
    }

    private fun Ready.withRefresh(
        error: SubagentsSidebarState.Failed? = null,
        refreshing: Boolean = error == null,
    ) = Ready(agentId, childIds, selectedCwd, this.query, hiddenCompletedCount, refreshing, error)

    private fun beginRefresh(request: Request) {
        val previous = source
        if (previous == null) mutableState.value = SubagentsSidebarState.Loading
        else if (!previous.ready.refreshing || previous.request !== request) {
            publish(request, previous.ready.withRefresh(), previous.revision, previous.connectionGen, valid = previous.valid)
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
        val tab = active.value?.tab ?: return
        mutableQuery.value = next
        retrying = false
        bindingToken++
        source?.valid = false
        val request = Request(tab, next, bindingToken)
        beginRefresh(request)
        active.value = request
    }

    override fun current(from: Ready, target: AgentId): Boolean = visibleRow(from, target) != null

    private fun visibleRow(from: Ready, target: AgentId): AgentSummary? {
        checkConnectionHealth()
        val origin = source ?: return null
        val request = origin.request
        if (origin.ready !== from || !origin.valid || origin.bindingToken != bindingToken ||
            (catalog.invalidations == null && origin.revision != revision) ||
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
