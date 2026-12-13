package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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

    /** Reconnection belongs to the G87 transport. Either a local query or a new frame supersedes a read. */
    @OptIn(ExperimentalCoroutinesApi::class)
    protected suspend fun <Q> observe(
        queries: Flow<Q>,
        onFailure: (Throwable) -> Unit,
        load: suspend (Q) -> Unit,
    ): Unit = owned {
        mounted.withLock {
            coroutineScope {
                val broadcastRevision = MutableStateFlow<Long?>(null)
                launch {
                    var subscription: Job? = null
                    refresh.collect {
                        // A terminal source can be retried explicitly; live reconnect backoff stays in RPC.
                        if (subscription?.isActive == true) return@collect
                        subscription = launch {
                            report(onFailure) {
                                reads.unifiedSessionCatalogNonce().collect {
                                    // Reconnects may deliver the same wire value, or a lower one.
                                    broadcastRevision.update { (it ?: 0L) + 1 }
                                }
                                error("Session catalog subscription ended unexpectedly (EOF)")
                            }
                            broadcastRevision.value = null
                        }
                    }
                }
                var currentRead: Job? = null
                combine(queries.distinctUntilChanged(), broadcastRevision, refresh) { query, revision, _ -> query to revision }
                    .conflate().collect { (query, revision) ->
                        currentRead?.cancel()
                        currentRead = if (revision == null) null else launch {
                            report(onFailure) { load(query) }
                        }
                    }
            }
        }
    }

    override suspend fun open(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.open(it) }; Unit }
    override suspend fun rename(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.rename(it) }; Unit }
    override suspend fun setCompletion(rootAgentId: AgentId, outcome: AgentCompletionOutcome?): Unit = owned {
        val row = row(rootAgentId)
        if (row != null && (row.completionStatus == null) == (outcome != null)) {
            actions.setCompletion(rootAgentId, outcome)
        }
    }
    protected suspend fun setArchivedRow(rootAgentId: AgentId, archived: Boolean): Unit = owned {
        val row = row(rootAgentId)
        if (row != null && !row.isChild &&
            ((archived && row.lifecycle == SessionLifecycle.Active) || (!archived && row.lifecycle.isArchived))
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
        it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion +
            (environmentId to !it.isEnvironmentExpanded(environmentId, focus)))
    }
    override fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) = model.update {
        it.copy(manualExpansion = it.manualExpansion + (key to !it.isDirectoryExpanded(key, focus)))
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

    override suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit) =
        observe(combine(state, focus) { snapshot, selected -> GroupQuery(snapshot.choices(), selected) }, {
            model.update { state -> state.copy(failure = it) }
            onFailure(it)
        }) { query ->
            val groups = reads.listSessionGroups()
            currentCoroutineContext().ensureActive()
            val snapshot = state.value.copy(groups = groups)
            if (snapshot.choices() != query.choices) return@observe
            val expanded = snapshot.visibleGroups.orEmpty().map { it.key }.filter {
                snapshot.isEnvironmentExpanded(it.environmentId, query.focus) && snapshot.isDirectoryExpanded(it, query.focus)
            }
            val pages = coroutineScope {
                expanded.map { key ->
                    async {
                        val page = reads.listSessionsInGroup(UnifiedSessionGroupQuery(
                            key.environmentId, key.cwd, snapshot.showArchived, snapshot.showScheduled,
                            snapshot.pageLimit(key),
                        ))
                        check(page.environmentId == key.environmentId &&
                            page.entries.all { it.environmentId == key.environmentId && it.cwd == key.cwd })
                        key to SessionGroupRows(page.entries.map { it.toCatalogRow() }, page.hiddenCount)
                    }
                }.awaitAll().toMap()
            }
            currentCoroutineContext().ensureActive()
            model.update {
                if (it.choices() == query.choices) it.copy(groups = groups, pages = pages, failure = null) else it
            }
        }
}

private data class GroupChoices(
    val archived: Boolean, val scheduled: Boolean, val expanded: Map<SessionGroupKey, Boolean>,
    val environments: Map<String, Boolean>, val limits: Map<SessionGroupKey, Int>,
)
private data class GroupQuery(val choices: GroupChoices, val focus: SessionGroupFocus?)
private fun SessionGroupsState.choices() =
    GroupChoices(showArchived, showScheduled, manualExpansion, manualEnvironmentExpansion, pageLimits)

private class TasksCatalog(scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions) :
    CatalogOwner(scope, reads, actions), TasksCatalogViewModel {
    private val model = MutableStateFlow(TasksCatalogState())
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
        }) { query ->
            val snapshot = reads.listTaskSessions(query)
            val entries = snapshot.entries.groupBy { it.taskStatus }
            val groups = TaskSessionStatus.entries.map { status ->
                TaskSessionGroup(status, entries[status].orEmpty().map { it.toCatalogRow() })
            }
            currentCoroutineContext().ensureActive()
            model.update {
                if (it.query() == query) it.copy(groups = groups, hiddenIdleCount = snapshot.hiddenIdleCount, failure = null)
                else it
            }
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
        hasError = hasError,
        offline = !environmentOnline,
        updatedAt = updatedAt,
        createdAt = createdAt,
        runnerKind = runnerKind,
        clientConfigId = clientConfigId,
        completionStatus = completionStatus,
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
