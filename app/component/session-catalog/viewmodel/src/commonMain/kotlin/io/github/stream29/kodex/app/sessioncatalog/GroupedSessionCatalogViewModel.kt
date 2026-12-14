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
        load: suspend (Q, CatalogEpoch) -> Unit,
    ): Unit = owned {
        mounted.withLock {
            coroutineScope {
                var nextRevision = 0L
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
                                    broadcastRevision.value = ++nextRevision
                                }
                                error("Session catalog subscription ended unexpectedly (EOF)")
                            }
                            broadcastRevision.value = null
                        }
                    }
                }
                var currentRead: Job? = null
                combine(queries.distinctUntilChanged(), broadcastRevision, refresh) { query, revision, refreshCount ->
                    Triple(query, revision, refreshCount)
                }.conflate().collect { (query, revision, refreshCount) ->
                    currentRead?.cancel()
                    currentRead = if (revision == null) null else launch {
                        report(onFailure) { load(query, CatalogEpoch(revision, refreshCount)) }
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
        var loadedEpoch: CatalogEpoch? = null
        var loadedGroups: List<UnifiedSessionGroupSummary>? = null
        var loadedFilters: GroupFilterFlags? = null
        var loadedPages: Map<SessionGroupKey, LoadedGroupPage> = emptyMap()

        val focusKeys = focus.map { it?.key }.distinctUntilChanged().onEach { latestFocusKey.value = it }
        observe(combine(state, focusKeys) { snapshot, focusKey -> snapshot.requestKey(focusKey) }, {
            model.update { state -> state.copy(failure = it) }
            onFailure(it)
        }) { query, epoch ->
            val current = state.value
            val filters = GroupFilterFlags(current.showArchived, current.showScheduled)
            val groupsRefreshRequired = loadedEpoch != epoch || loadedGroups == null
            val groups = if (groupsRefreshRequired) {
                reads.listSessionGroups().also { currentCoroutineContext().ensureActive() }
            } else {
                checkNotNull(loadedGroups)
            }
            val effectiveSnapshot = if (groupsRefreshRequired) current.copy(groups = groups) else current
            if (groupsRefreshRequired && effectiveSnapshot.choices() != state.value.choices()) return@observe
            val focusKey = latestFocusKey.value
            val expectedLimits = effectiveSnapshot.expandedLimits(focusKey)
            val reusablePages = if (!groupsRefreshRequired && loadedFilters == filters) loadedPages else emptyMap()
            val missing = expectedLimits.filter { (key, limit) ->
                val cached = reusablePages[key]
                cached == null || cached.limit < limit
            }
            if (!groupsRefreshRequired && missing.isEmpty()) {
                val nextPages = expectedLimits.keys.mapNotNull { key ->
                    reusablePages[key]?.let { key to it.rows }
                }.toMap()
                model.update { snapshot ->
                    if (snapshot.requestKey(latestFocusKey.value) == query &&
                        (snapshot.pages != nextPages || snapshot.failure != null)
                    ) {
                        snapshot.copy(pages = nextPages, failure = null)
                    } else snapshot
                }
                return@observe
            }
            val fetched = coroutineScope {
                missing.entries.map { (key, limit) ->
                    async {
                        val page = reads.listSessionsInGroup(UnifiedSessionGroupQuery(
                            key.environmentId, key.cwd, effectiveSnapshot.showArchived, effectiveSnapshot.showScheduled,
                            limit,
                        ))
                        check(page.environmentId == key.environmentId &&
                            page.entries.all { it.environmentId == key.environmentId && it.cwd == key.cwd })
                        key to LoadedGroupPage(limit, SessionGroupRows(page.entries.map { it.toCatalogRow() }, page.hiddenCount))
                    }
                }.awaitAll().toMap()
            }
            currentCoroutineContext().ensureActive()
            val mergedLoaded = reusablePages + fetched
            val publishedPages = expectedLimits.keys.mapNotNull { key ->
                mergedLoaded[key]?.let { key to it.rows }
            }.toMap()
            var published = false
            model.update { snapshot ->
                val targetSnapshot = snapshot.copy(groups = groups)
                val sameTarget = snapshot.showArchived == effectiveSnapshot.showArchived &&
                    snapshot.showScheduled == effectiveSnapshot.showScheduled &&
                    targetSnapshot.expandedLimits(latestFocusKey.value) == expectedLimits
                if (sameTarget) {
                    published = true
                    snapshot.copy(groups = groups, pages = publishedPages, failure = null)
                } else snapshot
            }
            if (published) {
                loadedEpoch = epoch
                loadedGroups = groups
                loadedFilters = filters
                loadedPages = mergedLoaded
            }
        }
    }
}

private val FocusKeyAgentId = AgentId(0)

private data class CatalogEpoch(val revision: Long, val refresh: Long)

private data class GroupFilterFlags(val showArchived: Boolean, val showScheduled: Boolean)

private data class LoadedGroupPage(val limit: Int, val rows: SessionGroupRows)

private data class GroupChoices(
    val archived: Boolean, val scheduled: Boolean, val expanded: Map<SessionGroupKey, Boolean>,
    val environments: Map<String, Boolean>, val limits: Map<SessionGroupKey, Int>,
)

private sealed interface GroupRequestKey {
    data class Pending(val choices: GroupChoices, val focusKey: SessionGroupKey?) : GroupRequestKey
    data class Resolved(
        val showArchived: Boolean,
        val showScheduled: Boolean,
        val expandedLimits: Map<SessionGroupKey, Int>,
    ) : GroupRequestKey
}

private fun SessionGroupsState.choices() =
    GroupChoices(showArchived, showScheduled, manualExpansion, manualEnvironmentExpansion, pageLimits)

private fun SessionGroupsState.expandedLimits(focusKey: SessionGroupKey?): Map<SessionGroupKey, Int> {
    val focus = focusKey?.let { SessionGroupFocus(it, FocusKeyAgentId) }
    return buildMap {
        for (group in visibleGroups.orEmpty()) {
            val key = group.key
            if (isEnvironmentExpanded(key.environmentId, focus) && isDirectoryExpanded(key, focus)) {
                put(key, pageLimit(key))
            }
        }
    }
}

private fun SessionGroupsState.requestKey(focusKey: SessionGroupKey?): GroupRequestKey =
    if (groups == null) GroupRequestKey.Pending(choices(), focusKey)
    else GroupRequestKey.Resolved(showArchived, showScheduled, expandedLimits(focusKey))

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
        }) { query, _ ->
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
