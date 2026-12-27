package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val EmptyEnvironments = MutableStateFlow(emptyList<EnvironmentDescriptor>()).asStateFlow()

public actual fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>> = EmptyEnvironments

public actual fun createSessionGroupsViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
    initialFolds: SessionCatalogManualFolds?,
): SessionGroupsViewModel = GroupedCatalog(scope, reads, actions, initialFolds)

public actual fun createTasksCatalogViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
    initialFolds: TasksCatalogManualFolds?,
): TasksCatalogViewModel = TasksCatalog(scope, reads, actions, initialFolds)

internal abstract class CatalogActions(
    scope: CoroutineScope,
    protected val reads: SessionGroupReads,
    protected val actions: SessionGroupActions,
) : SessionRowActions, AutoCloseable {
    private val owner = Job(scope.coroutineContext[Job])
    internal val ownerActive: Boolean get() = owner.isActive
    private val dispatcher = scope.coroutineContext.minusKey(Job)
    private val mounted = Mutex()
    private var slot: ObservedQuerySlot<*, *>? = null
    protected abstract fun contains(id: AgentId, accept: (showArchived: Boolean) -> Boolean = { true }): Boolean
    protected val store = actions.store

    init { owner.invokeOnCompletion { store.releaseCatalog(this) } }

    fun refresh() { slot?.refresh() }

    protected suspend fun owned(block: suspend () -> Unit): Unit = coroutineScope {
        val binding = owner.invokeOnCompletion { cancel() }
        try {
            withContext(dispatcher) { owner.ensureActive(); block() }
        } finally {
            binding.dispose()
        }
    }

    protected suspend fun <Q : Any, R> observe(
        queries: Flow<Q>,
        scopeOf: (Q) -> CatalogScope,
        onFailure: (Throwable) -> Unit,
        load: suspend (Q, Long, R?, invalidate: () -> Unit, requestImmediateRefresh: () -> Unit) -> R,
    ): Unit = owned {
        mounted.withLock {
            coroutineScope {
                val scoped = reads.catalogInvalidations()
                slot = if (scoped != null) {
                    observeScopedQueryWithInvalidation<Q, R>(
                        this, queries, scoped, scopeOf,
                        trailingWindow = 250.milliseconds,
                        onFailure = { _, cause -> onFailure(cause) },
                        fetch = { current, epoch, previous, _, invalidate, immediate ->
                            load(current, epoch, previous, invalidate, immediate)
                        },
                    )
                } else {
                    observeQueryWithInvalidation(
                        this, queries, reads.unifiedSessionCatalogNonce(),
                        trailingWindow = Duration.ZERO,
                        onFailure = { _, cause -> onFailure(cause) },
                        fetch = load,
                    )
                }
                try { awaitCancellation() } finally { slot?.close(); slot = null }
            }
        }
    }

    override suspend fun open(rootAgentId: AgentId) = owned { if (contains(rootAgentId)) actions.open(rootAgentId) }
    override suspend fun rename(rootAgentId: AgentId) = owned { if (contains(rootAgentId)) actions.rename(rootAgentId) }
    suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = owned {
        val accepted = contains(rootAgentId) { showArchived ->
            store.summaries.value[rootAgentId].catalogArchiveTarget(showArchived) == archived
        }
        if (accepted) actions.setArchived(rootAgentId, archived)
    }
    override suspend fun requestDelete(rootAgentId: AgentId) = owned {
        if (contains(rootAgentId) && store.summaries.value[rootAgentId].isIdleForDeletion) actions.requestDelete(rootAgentId)
    }
    override fun close() = owner.cancel()
}

private fun sanitizeSessionCatalogManualFolds(folds: SessionCatalogManualFolds): SessionCatalogManualFolds =
    SessionCatalogManualFolds(
        manualEnvironmentExpansion = folds.manualEnvironmentExpansion.filterKeys { it.isNotBlank() },
        manualExpansion = folds.manualExpansion.filterKeys { it.isValid() },
    )

private class GroupedCatalog(
    scope: CoroutineScope,
    reads: SessionGroupReads,
    actions: SessionGroupActions,
    initialFolds: SessionCatalogManualFolds? = null,
) : CatalogActions(scope, reads, actions), SessionGroupsViewModel {
    private val initialSanitizedFolds = initialFolds?.let(::sanitizeSessionCatalogManualFolds)
    private val model = MutableStateFlow(
        if (initialSanitizedFolds == null) {
            SessionGroupsState()
        } else {
            SessionGroupsState(
                manualEnvironmentExpansion = initialSanitizedFolds.manualEnvironmentExpansion,
                manualExpansion = initialSanitizedFolds.manualExpansion,
            )
        },
    )
    private val manualFolds = createManualFoldPersistence<SessionCatalogManualFolds>()
    override val state = model.asStateFlow()
    override val environments = reads.environments
    override val localFoldsPersistence = manualFolds.persistence

    override fun setShowArchived(enabled: Boolean) = model.update {
        it.copy(showArchived = enabled)
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        it.copy(showScheduled = enabled)
    }
    override fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?) {
        manualFolds.recordManualEdit {
            val updated = model.updateAndGet {
                val nextExpanded = !it.isEnvironmentExpanded(environmentId, focus)
                it.copy(
                    manualEnvironmentExpansion = it.manualEnvironmentExpansion + (environmentId to nextExpanded),
                    pages = if (nextExpanded) it.pages else it.pages.filterKeys { key -> key.environmentId != environmentId },
                )
            }
            sanitizeSessionCatalogManualFolds(
                SessionCatalogManualFolds(updated.manualEnvironmentExpansion, updated.manualExpansion),
            )
        }
    }
    override fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) {
        manualFolds.recordManualEdit {
            val updated = model.updateAndGet {
                val nextExpanded = !it.isDirectoryExpanded(key, focus)
                it.copy(
                    manualExpansion = it.manualExpansion + (key to nextExpanded),
                    pages = if (nextExpanded) it.pages else it.pages - key,
                )
            }
            sanitizeSessionCatalogManualFolds(
                SessionCatalogManualFolds(updated.manualEnvironmentExpansion, updated.manualExpansion),
            )
        }
    }
    override fun restoreManualFolds(folds: SessionCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        val sanitized = sanitizeSessionCatalogManualFolds(folds)
        model.update { current ->
            current.copy(
                manualEnvironmentExpansion = sanitized.manualEnvironmentExpansion,
                manualExpansion = sanitized.manualExpansion,
                pages = current.pages.filterKeys { key ->
                    sanitized.manualEnvironmentExpansion[key.environmentId] != false &&
                        sanitized.manualExpansion[key] != false
                },
            )
        }
    }
    override fun showMore(key: SessionGroupKey) = model.update {
        it.copy(pageLimits = it.pageLimits + (key to nextPageLimit(it.pageLimit(key))))
    }
    override fun showLess(key: SessionGroupKey) = model.update { it.copy(pageLimits = it.pageLimits - key) }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = owned {
        val target = environmentId?.takeIf(String::isNotBlank)
        val status = environments.value.firstOrNull { it.environmentId.value == target }?.status
        check(canStartSessionIn(target, status)) {
            "Cannot start a session: the environment is ${status?.name?.lowercase() ?: "unavailable"}."
        }
        actions.requestNewSession(target, cwd)
    }
    override fun contains(id: AgentId, accept: (showArchived: Boolean) -> Boolean): Boolean {
        val snapshot = state.value
        return snapshot.visibleGroups.orEmpty().asSequence().flatMap { snapshot.visibleEntries(it.key) }
            .any { it.agentId == id } && accept(snapshot.showArchived)
    }

    override suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit) {
        val latestFocusKey = MutableStateFlow<SessionGroupKey?>(null)
        val focusKeys = focus.map { it?.key }.distinctUntilChanged().onEach { latestFocusKey.value = it }
        observe<CatalogReadQuery.View, LoadedGroups?>(
            combine(state, focusKeys) { snapshot, focusKey -> snapshot.query(focusKey) },
            scopeOf = { CatalogScope.Sessions },
            onFailure = {
                model.update { state -> state.copy(failure = it) }
                onFailure(it)
            },
        ) { query, epoch, cache: LoadedGroups?, invalidate, _ ->
            val previous = cache?.takeIf {
                it.epoch == epoch && it.query.showArchived == query.showArchived && it.query.showScheduled == query.showScheduled
            }
            store.beginRead().use { read ->
                val fresh = mutableListOf<AgentSummary>()
                val next = loadGroups(query, epoch, previous, fresh)
                currentCoroutineContext().ensureActive()
                if (model.value.query(latestFocusKey.value) != query) return@use cache
                val pages = next.pages.mapValues { it.value.rows }
                val members = mutableSetOf<AgentId>()
                if (!pages.values.all { page -> page.entries.all { members.add(it.agentId) } }) {
                    members.clear()
                    check(fresh.all { members.add(it.agentId) }) {
                        "Session catalog response contains duplicate root agent IDs."
                    }
                    invalidate()
                    return@use null
                }
                read.commit(fresh, this, retained = members)
                model.update { it.copy(groups = next.groups, pages = pages, failure = null) }
                next
            }
        }
    }

    private suspend fun loadGroups(
        query: CatalogReadQuery.View, epoch: Long, previous: LoadedGroups?, fresh: MutableList<AgentSummary>,
    ): LoadedGroups {
        fun UnifiedSessionGroupPage.loaded(key: Key, limit: Int): LoadedGroupPage {
            check(environmentId == key.environmentId && entries.all { it.environmentId == key.environmentId && it.cwd == key.cwd })
            entries.mapTo(fresh) { it.summary() }
            return LoadedGroupPage(limit, SessionGroupRows(entries.map { it.index() }, hiddenCount))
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

private data class LoadedGroupPage(val limit: Int, val rows: SessionGroupRows)

private data class LoadedGroups(
    val epoch: Long,
    val query: CatalogReadQuery.View,
    val groups: List<UnifiedSessionGroupSummary>,
    val pages: Map<SessionGroupKey, LoadedGroupPage>,
)

internal enum class TasksPublication { Published, QueryChanged, Inactive }

internal inline fun List<TaskSessionGroup>.withoutDeletedRoots(
    deleted: (AgentId) -> Boolean,
): List<TaskSessionGroup> = map { group ->
    val rows = group.rows.filterNot { deleted(it.agentId) }
    if (rows.size == group.rows.size) group else group.copy(rows = rows)
}

internal class TasksCatalog(
    scope: CoroutineScope,
    reads: SessionGroupReads,
    actions: SessionGroupActions,
    initialFolds: TasksCatalogManualFolds? = null,
) : CatalogActions(scope, reads, actions), TasksCatalogViewModel {
    private val model = MutableStateFlow(
        if (initialFolds == null) {
            TasksCatalogState()
        } else {
            TasksCatalogState(manualEnvironmentExpansion = initialFolds.manualEnvironmentExpansion)
        },
    )
    private val manualFolds = createManualFoldPersistence<TasksCatalogManualFolds>()
    override val state = model.asStateFlow()
    override val environments = reads.environments
    override val localFoldsPersistence = manualFolds.persistence
    override fun setShowArchived(enabled: Boolean) = model.update {
        it.copy(showArchived = enabled)
    }
    override fun setShowScheduled(enabled: Boolean) = model.update {
        it.copy(showScheduled = enabled)
    }
    override fun showMoreIdle() = model.update { it.copy(idleLimit = nextPageLimit(it.idleLimit)) }
    override fun showLessIdle() = model.update { it.copy(idleLimit = InitialTasksIdleLimit) }
    override fun toggleEnvironment(key: TaskEnvironmentKey) {
        manualFolds.recordManualEdit {
            val updated = model.updateAndGet {
                it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion + (key to !it.isEnvironmentExpanded(key)))
            }
            TasksCatalogManualFolds(updated.manualEnvironmentExpansion)
        }
    }
    override fun restoreManualFolds(folds: TasksCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        model.update { current ->
            current.copy(manualEnvironmentExpansion = folds.manualEnvironmentExpansion)
        }
    }
    override fun contains(id: AgentId, accept: (showArchived: Boolean) -> Boolean): Boolean {
        val current = state.value
        return current.groups.orEmpty().any { group ->
            group.rows.any { it.agentId == id && current.isEnvironmentExpanded(TaskEnvironmentKey(group.status, it.environmentId)) }
        } && accept(current.showArchived)
    }
    internal fun removeRoot(id: AgentId) = model.update { current ->
        val groups = current.groups ?: return@update current
        current.copy(groups = groups.withoutDeletedRoots { it == id })
    }

    internal fun matches(query: UnifiedTasksQuery): Boolean = model.value.query() == query

    internal fun publishGroups(groups: List<TaskSessionGroup>, hiddenIdleCount: Int) = model.update {
        it.copy(groups = groups, hiddenIdleCount = hiddenIdleCount, failure = null)
    }

    override suspend fun observeTasks(onFailure: (Throwable) -> Unit) {
        // The slot may be cancelled after publication but before it saves its fetch result.
        var published: Pair<UnifiedTasksQuery, Long>? = null
        observe<UnifiedTasksQuery, Unit>(
            state.map { it.query() },
            scopeOf = { CatalogScope.Tasks(it.includeArchived, it.includeScheduled) },
            onFailure = {
                model.update { state -> state.copy(failure = it) }
                onFailure(it)
            },
        ) { query, epoch, _, _, requestImmediateRefresh ->
            val key = query to epoch
            if (published == key && state.value.failure == null) return@observe
            val job = currentCoroutineContext().job
            val result = store.beginRead().use { read ->
                val snapshot = reads.listTaskSessions(query)
                job.ensureActive()
                if (!ownerActive) return@use TasksPublication.Inactive
                if (!matches(query)) return@use TasksPublication.QueryChanged
                val entries = snapshot.entries.groupBy { it.taskStatus }
                val groups = TaskSessionStatus.entries.map { status ->
                    TaskSessionGroup(status, entries[status].orEmpty().map { it.index() })
                }
                val rows = snapshot.entries.map { it.summary() }
                try {
                    if (read is MemorySummaries.ReadTicket) {
                        read.commitTasks(this, job, query, rows, groups, snapshot.hiddenIdleCount)
                    } else {
                        read.commit(rows, this)
                        publishGroups(groups, snapshot.hiddenIdleCount)
                        TasksPublication.Published
                    }
                } catch (failure: Throwable) {
                    // An observer can throw after the previous catalog's summaries were evicted.
                    published = null
                    throw failure
                }
            }
            when (result) {
                TasksPublication.Published -> published = key
                TasksPublication.Inactive -> Unit
                TasksPublication.QueryChanged -> {
                    // A conflated change back to this query need not start a new collector.
                    if (!job.isActive || !ownerActive) return@observe
                    state.first { it.query() == query }
                    if (job.isActive && ownerActive) requestImmediateRefresh()
                }
            }
        }
    }
}

private fun TasksCatalogState.query() = UnifiedTasksQuery(
    includeArchived = showArchived, includeScheduled = showScheduled, idleLimit = idleLimit,
)

private fun nextPageLimit(limit: Int): Int = limit.coerceAtMost(Int.MAX_VALUE - 25) + 25

private fun UnifiedSessionEntry.index() = SessionCatalogRow(rootAgentId, cwd, environmentId, lifecycle.kind)
