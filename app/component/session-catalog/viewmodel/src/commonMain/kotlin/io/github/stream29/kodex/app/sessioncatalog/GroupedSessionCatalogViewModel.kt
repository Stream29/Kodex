package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val EmptyEnvironments = MutableStateFlow(emptyList<EnvironmentDescriptor>()).asStateFlow()

public actual fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>> = EmptyEnvironments

public actual fun createSessionGroupsViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
): SessionGroupsViewModel = GroupedCatalog(scope, reads, actions)

public actual fun createTasksCatalogViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
): TasksCatalogViewModel = TasksCatalog(scope, reads, actions)

private abstract class CatalogOwner(
    scope: CoroutineScope,
    protected val reads: SessionGroupReads,
    protected val actions: SessionGroupActions,
) : SessionRowActions, AutoCloseable {
    private val owner = Job(scope.coroutineContext[Job])
    private val dispatcher = scope.coroutineContext.minusKey(Job)
    private val mounted = Mutex()
    private val refresh = MutableStateFlow(0L)
    private var lastFrame: CatalogFrame? = null
    protected abstract fun row(rootAgentId: AgentId): SessionCatalogRow?

    protected fun invalidate() = refresh.update { it + 1 }

    protected suspend fun <T> owned(block: suspend () -> T): T = coroutineScope {
        val binding = owner.invokeOnCompletion { cancel() }
        try {
            withContext(dispatcher) { owner.ensureActive(); block() }
        } finally {
            binding.dispose()
        }
    }

    /** Local choices supersede a read. G87 invalidations queue just the latest follow-up. */
    protected suspend fun <Q> observe(
        queries: Flow<Q>,
        onFailure: (Throwable) -> Unit,
        load: suspend (Q, CatalogEpoch) -> Unit,
    ): Unit = owned {
        mounted.withLock {
            coroutineScope {
                val frame = MutableStateFlow(CatalogFrame(null))
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var subscription: Job? = null
                    refresh.collect {
                        // A terminal source can be retried explicitly; live reconnect backoff stays in RPC.
                        if (subscription?.isActive == true) return@collect
                        subscription = launch(start = CoroutineStart.UNDISPATCHED) {
                            report(onFailure) {
                                val source = reads.unifiedSessionCatalogNonce()
                                var replay = (source as? SharedFlow<Long>)?.replayCache?.lastOrNull()
                                source.collect { revision ->
                                    val next = lastFrame?.takeIf { it.revision == revision && revision == replay }
                                        ?: CatalogFrame(revision)
                                    replay = null
                                    lastFrame = next
                                    frame.value = next
                                }
                                error("Session catalog subscription ended unexpectedly (EOF)")
                            }
                            lastFrame = null
                        }
                    }
                }
                queries.distinctUntilChanged().collectLatest { query ->
                    // A cold read need not wait for G87. Its first frame covers any subscription gap.
                    combine(frame, refresh, ::CatalogEpoch).conflate().collect { epoch ->
                        report(onFailure) { load(query, epoch) }
                    }
                }
            }
        }
    }

    override suspend fun open(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.open(it) }; Unit }
    override suspend fun rename(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.rename(it) }; Unit }
    protected suspend fun setArchivedRow(rootAgentId: AgentId, archived: Boolean): Unit = owned {
        val row = row(rootAgentId)
        if (row != null && !row.isChild &&
            ((archived && row.lifecycle == SessionLifecycle.Active) || (!archived && row.lifecycle?.isArchived == true))
        ) {
            actions.setArchived(rootAgentId, archived)
        }
    }
    override suspend fun requestDelete(rootAgentId: AgentId) = owned {
        row(rootAgentId)?.takeIf { canDeleteSession(it.running) }?.let { actions.requestDelete(it) }; Unit
    }
    override fun close() = owner.cancel()
}

private class GroupedCatalog(scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions) :
    CatalogOwner(scope, reads, actions), SessionGroupsViewModel {
    private val model = MutableStateFlow(SessionGroupsState())
    private var loaded: LoadedGroups? = null
    override val state = model.asStateFlow()
    override val environments = reads.environments

    override fun refresh() = invalidate()
    override fun setShowArchived(enabled: Boolean) = model.update {
        it.copy(showArchived = enabled)
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        it.copy(showScheduled = enabled)
    }
    override fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?) = model.update {
        val nextExpanded = !it.isEnvironmentExpanded(environmentId, focus)
        it.copy(
            manualEnvironmentExpansion = it.manualEnvironmentExpansion + (environmentId to nextExpanded),
            pages = if (nextExpanded) it.pages else it.pages.filterKeys { key -> key.environmentId != environmentId },
        )
    }
    override fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) = model.update {
        val nextExpanded = !it.isDirectoryExpanded(key, focus)
        it.copy(
            manualExpansion = it.manualExpansion + (key to nextExpanded),
            pages = if (nextExpanded) it.pages else it.pages - key,
        )
    }
    override fun showMore(key: SessionGroupKey) = model.update {
        it.copy(pageLimits = it.pageLimits + (key to nextPageLimit(it.pageLimit(key))))
    }
    override fun showLess(key: SessionGroupKey) = model.update { it.copy(pageLimits = it.pageLimits - key) }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = setArchivedRow(rootAgentId, archived)
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = owned {
        val target = environmentId?.takeIf(String::isNotBlank)
        val status = environments.value.firstOrNull { it.environmentId.value == target }?.status
        check(canStartSessionIn(target, status)) {
            "Cannot start a session: the environment is ${status?.name?.lowercase() ?: "unavailable"}."
        }
        actions.requestNewSession(target, cwd)
    }
    override fun row(rootAgentId: AgentId): SessionCatalogRow? {
        val snapshot = state.value
        return snapshot.visibleGroups.orEmpty().asSequence().flatMap { snapshot.visibleEntries(it.key) }
            .find { it.rootAgentId == rootAgentId }
    }

    override suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit) {
        val latestFocusKey = MutableStateFlow<SessionGroupKey?>(null)
        val focusKeys = focus.map { it?.key }.distinctUntilChanged().onEach { latestFocusKey.value = it }
        observe(combine(state, focusKeys) { snapshot, focusKey -> snapshot.query(focusKey) }, {
            model.update { state -> state.copy(failure = it) }
            onFailure(it)
        }) { query, epoch ->
            val next = loadGroups(query, epoch)
            currentCoroutineContext().ensureActive()
            val pages = next.pages.mapValues { it.value.rows }
            model.update { current ->
                if (current.query(latestFocusKey.value) != query) current
                else current.copy(groups = next.groups, pages = pages, failure = null)
            }
            loaded = next
        }
    }

    private suspend fun loadGroups(query: CatalogReadQuery.View, epoch: CatalogEpoch): LoadedGroups {
        val previous = loaded?.takeIf {
            it.epoch == epoch && it.query.showArchived == query.showArchived &&
                it.query.showScheduled == query.showScheduled
        }
        if (previous != null) {
            val limits = query.expandedLimits(previous.groups)
            val missing = limits.filter { (key, limit) -> (previous.pages[key]?.limit ?: -1) < limit }
            if (missing.size <= 1) {
                val pages = previous.pages.filterKeys { it in limits }.toMutableMap()
                for ((key, limit) in missing) {
                    val request = UnifiedSessionGroupQuery(
                        key.environmentId, key.cwd, query.showArchived, query.showScheduled, limit,
                    )
                    val result = reads.readCatalog(CatalogReadQuery.GroupPage(request)) as CatalogReadResult.GroupPage
                    pages[key] = result.page.loaded(key, limit)
                }
                return previous.copy(query = query, pages = pages)
            }
        }
        val view = reads.readCatalog(query) as CatalogReadResult.View
        val limits = query.expandedLimits(view.groups)
        check(view.pages.size == limits.size && view.pages.map { it.key }.toSet() == limits.keys)
        val pages = view.pages.associate { (key, page) -> key to page.loaded(key, limits.getValue(key)) }
        return LoadedGroups(epoch, query, view.groups, pages)
    }
}

private class CatalogFrame(val revision: Long?)
private data class CatalogEpoch(val frame: CatalogFrame, val refresh: Long)

private data class LoadedGroupPage(val limit: Int, val rows: SessionGroupRows)

private data class LoadedGroups(
    val epoch: CatalogEpoch,
    val query: CatalogReadQuery.View,
    val groups: List<UnifiedSessionGroupSummary>,
    val pages: Map<SessionGroupKey, LoadedGroupPage>,
)

private fun UnifiedSessionGroupPage.loaded(key: Key, limit: Int): LoadedGroupPage {
    check(environmentId == key.environmentId && entries.all { it.environmentId == key.environmentId && it.cwd == key.cwd })
    return LoadedGroupPage(limit, SessionGroupRows(entries.map { it.toCatalogRow() }, hiddenCount))
}

private class TasksCatalog(scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions) :
    CatalogOwner(scope, reads, actions), TasksCatalogViewModel {
    private val model = MutableStateFlow(TasksCatalogState())
    private var loaded: Pair<UnifiedTasksQuery, CatalogEpoch>? = null
    override val state = model.asStateFlow()
    override val environments = reads.environments
    override fun refresh() = invalidate()
    override fun setShowArchived(enabled: Boolean) = model.update {
        it.copy(showArchived = enabled)
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        it.copy(showScheduled = enabled)
    }
    override fun showMoreIdle() = model.update { it.copy(idleLimit = nextPageLimit(it.idleLimit)) }
    override fun showLessIdle() = model.update { it.copy(idleLimit = 20) }
    override fun toggleEnvironment(key: TaskEnvironmentKey) = model.update {
        it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion + (key to !it.isEnvironmentExpanded(key)))
    }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = setArchivedRow(rootAgentId, archived)
    override fun row(rootAgentId: AgentId) = state.value.groups.orEmpty().asSequence().flatMap { it.rows }.find { it.rootAgentId == rootAgentId }
    override suspend fun observeTasks(onFailure: (Throwable) -> Unit) =
        observe(state.map { it.query() }, {
            model.update { state -> state.copy(failure = it) }
            onFailure(it)
        }) { query, epoch ->
            if (loaded == (query to epoch) && state.value.failure == null) return@observe
            val snapshot = reads.listTaskSessions(query)
            val entries = snapshot.entries.groupBy { it.taskStatus }
            val groups = TaskSessionStatus.entries.map { status ->
                TaskSessionGroup(status, entries[status].orEmpty().map { it.toCatalogRow() })
            }
            currentCoroutineContext().ensureActive()
            model.update { current ->
                if (current.query() == query) current.copy(groups = groups, hiddenIdleCount = snapshot.hiddenIdleCount, failure = null)
                else current
            }
            if (state.value.query() == query) loaded = query to epoch
        }
}

private fun TasksCatalogState.query() = UnifiedTasksQuery(
    includeArchived = showArchived, includeScheduled = showScheduled, idleLimit = idleLimit,
)

private fun nextPageLimit(limit: Int): Int = limit.coerceAtMost(Int.MAX_VALUE - 25) + 25

private fun UnifiedSessionEntry.toCatalogRow() =
    SessionCatalogRow(
        rootAgentId = rootAgentId,
        name = name,
        cwd = cwd,
        environmentId = environmentId,
        lifecycle = lifecycle,
        running = running,
        hasPendingAsk = hasPendingAsk,
        awaitingEvent = awaitingEvent,
        hasError = hasError,
        offline = !environmentOnline,
        updatedAt = updatedAt,
        createdAt = createdAt,
        runnerKind = runnerKind,
        clientConfigId = clientConfigId,
    )

private suspend inline fun report(onFailure: (Throwable) -> Unit, work: () -> Unit) {
    try {
        work()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        onFailure(failure)
    }
}
