package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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

    /** Read after the first G87 frame; local query changes cancel reads, invalidations do not. */
    protected suspend fun <Q> observe(
        queries: Flow<Q>,
        onFailure: (Throwable) -> Unit,
        load: suspend (Q) -> Unit,
    ): Unit = owned {
        mounted.withLock {
            coroutineScope {
                val broadcastRevision = MutableStateFlow<Long?>(null)
                launch {
                    var backoff = 1_000L
                    while (isActive) {
                        report(onFailure) {
                            reads.unifiedSessionCatalogNonce().collect {
                                backoff = 1_000L
                                // Reconnects may deliver the same wire value, or a lower one.
                                broadcastRevision.update { (it ?: 0L) + 1 }
                            }
                            error("Session catalog subscription ended unexpectedly (EOF)")
                        }
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(8_000L)
                    }
                }
                queries.distinctUntilChanged().collectLatest { query ->
                    combine(broadcastRevision.filterNotNull(), refresh) { _, _ -> Unit }
                        .conflate()
                        .collect { report(onFailure) { load(query) } }
                }
            }
        }
    }

    override suspend fun open(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.open(it) }; Unit }
    override suspend fun rename(rootAgentId: AgentId) = owned { row(rootAgentId)?.let { actions.rename(it) }; Unit }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = owned {
        if (row(rootAgentId) != null) actions.setArchived(rootAgentId, archived)
    }

    override suspend fun completeFailed(rootAgentId: AgentId) = owned {
        if (row(rootAgentId) != null) actions.completeFailed(rootAgentId)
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
        if (it.showArchived == enabled) it else it.copy(showArchived = enabled, pages = emptyMap())
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        if (it.showScheduled == enabled) it else it.copy(showScheduled = enabled, pages = emptyMap())
    }
    override fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?) = model.update {
        it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion +
            (environmentId to !it.isEnvironmentExpanded(environmentId, focus)))
    }
    override fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) = model.update {
        it.copy(manualExpansion = it.manualExpansion + (key to !it.isDirectoryExpanded(key, focus)))
    }
    override fun toggleLimit(key: SessionGroupKey) = model.update {
        it.copy(expandedLimitGroups = if (key in it.expandedLimitGroups) it.expandedLimitGroups - key
        else it.expandedLimitGroups + key)
    }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = owned {
        val target = environmentId?.takeIf(String::isNotBlank)
        val status = environments.value.firstOrNull { it.environmentId.value == target }?.status
        check(canStartSessionIn(target, status)) {
            "Cannot start a session in environment $target: ${status?.name ?: "unavailable"}."
        }
        actions.requestNewSession(target, cwd)
    }
    override fun row(rootAgentId: AgentId): SessionCatalogRow? {
        val snapshot = state.value
        return snapshot.pages.keys.asSequence().flatMap { snapshot.visibleEntries(it) }.find { it.rootAgentId == rootAgentId }
    }

    override suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit) =
        observe(combine(state, focus) { snapshot, selected -> GroupQuery(snapshot.choices(), selected) }, onFailure) { query ->
            val groups = reads.listSessionGroups().sortedWith(
                compareBy<UnifiedSessionGroupSummary> { it.cwd == null }.thenByDescending { it.latestUpdatedAt }
                    .thenBy { it.environmentId }.thenBy { it.cwd },
            )
            currentCoroutineContext().ensureActive()
            model.update { it.copy(groups = groups) }
            val snapshot = state.value
            if (snapshot.choices() != query.choices) return@observe
            val expanded = snapshot.visibleGroups.orEmpty().map { it.key }.filter {
                snapshot.isEnvironmentExpanded(it.environmentId, query.focus) && snapshot.isDirectoryExpanded(it, query.focus)
            }
            model.update { it.copy(pages = it.pages.filterKeys { key -> key in expanded }) }
            coroutineScope {
                expanded.map { key ->
                    launch {
                        report(onFailure) {
                            val page = reads.listSessionsInGroup(UnifiedSessionGroupQuery(
                                key.environmentId, key.cwd, snapshot.showArchived, snapshot.showScheduled,
                                if (key in snapshot.expandedLimitGroups) null else 5,
                            ))
                            check(page.environmentId == key.environmentId &&
                                page.entries.all { it.environmentId == key.environmentId && it.cwd == key.cwd })
                            currentCoroutineContext().ensureActive()
                            model.update {
                                if (it.choices() != query.choices) it
                                else it.copy(pages = it.pages + (key to SessionGroupRows(
                                    page.entries.map { row -> row.toCatalogRow() }, page.hiddenCount,
                                )))
                            }
                        }
                    }
                }.joinAll()
            }
        }
}

private data class GroupChoices(
    val archived: Boolean, val scheduled: Boolean, val expanded: Map<SessionGroupKey, Boolean>,
    val environments: Map<String, Boolean>, val limits: Set<SessionGroupKey>,
)
private data class GroupQuery(val choices: GroupChoices, val focus: SessionGroupFocus?)
private fun SessionGroupsState.choices() =
    GroupChoices(showArchived, showScheduled, manualExpansion, manualEnvironmentExpansion, expandedLimitGroups)

private class TasksCatalog(scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions) :
    CatalogOwner(scope, reads, actions), TasksCatalogViewModel {
    private val model = MutableStateFlow(TasksCatalogState())
    override val state = model.asStateFlow()
    override val environments = reads.environments
    override fun refresh() = invalidate()
    override fun setShowArchived(enabled: Boolean) = model.update {
        if (it.showArchived == enabled) it else it.copy(showArchived = enabled, groups = null)
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        if (it.showScheduled == enabled) it else it.copy(showScheduled = enabled, groups = null)
    }
    override fun toggleEnvironment(key: TaskEnvironmentKey) = model.update {
        it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion + (key to !it.isEnvironmentExpanded(key)))
    }
    override fun row(rootAgentId: AgentId) = state.value.groups.orEmpty().asSequence().flatMap { it.rows }.find { it.rootAgentId == rootAgentId }
    override suspend fun observeTasks(onFailure: (Throwable) -> Unit) =
        observe(state.map { it.query() }, onFailure) { query ->
            val entries = reads.listTaskSessions(query).entries.groupBy { it.taskStatus }
            val groups = TaskSessionStatus.entries.map { status ->
                TaskSessionGroup(status, entries[status].orEmpty().map { it.toCatalogRow() })
            }
            currentCoroutineContext().ensureActive()
            model.update { if (it.query() == query) it.copy(groups = groups) else it }
        }
}

private fun TasksCatalogState.query() = UnifiedTasksQuery(showArchived, showScheduled)

private fun UnifiedSessionEntry.toCatalogRow() =
    SessionCatalogRow(
        rootAgentId = rootAgentId,
        name = name,
        cwd = cwd,
        environmentId = environmentId,
        archived = archived,
        completionStatus = completionStatus,
        hasSchedule = hasSchedule,
        running = running,
        hasPendingAsk = hasPendingAsk,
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
        onFailure(failure)
    }
}
