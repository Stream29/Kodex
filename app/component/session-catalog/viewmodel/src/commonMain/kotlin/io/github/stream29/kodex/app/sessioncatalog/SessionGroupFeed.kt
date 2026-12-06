package io.github.stream29.kodex.app.sessioncatalog

import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.key
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Catalog-owned data and choices; an observing panel lends the subscription lifetime. */
internal class SessionGroupFeed(private val reads: SessionGroupReads) {
    private val mounted = Mutex()
    private val mutableState = MutableStateFlow(SessionGroupsState())
    private val refreshEpoch = MutableStateFlow(0L)
    val state: StateFlow<SessionGroupsState> = mutableState.asStateFlow()

    fun refresh() = refreshEpoch.update { it + 1 }

    fun toggleArchivedDirectories() =
        mutableState.update { it.copy(showArchivedDirectories = !it.showArchivedDirectories) }

    fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?) = mutableState.update { state ->
        if (!state.hasEnvironment(environmentId)) state
        else state.copy(
            manualEnvironmentExpansion = state.manualEnvironmentExpansion +
                (environmentId to !state.isEnvironmentExpanded(environmentId, focus)),
        )
    }

    fun toggleEnvironmentArchived(environmentId: String) = mutableState.update { state ->
        if (!state.hasEnvironment(environmentId)) state
        else state.copy(
            environmentArchiveVisibility = state.environmentArchiveVisibility +
                (environmentId to !state.showsArchivedInEnvironment(environmentId)),
        )
    }

    private fun SessionGroupsState.hasEnvironment(id: String) =
        id in sessionEnvironmentIds || reads.environments.value.any { it.environmentId.value == id }

    fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) = mutableState.update { state ->
        if (state.visibleGroups.orEmpty().none { it.key == key }) state
        else state.copy(manualExpansion = state.manualExpansion + (key to !state.isDirectoryExpanded(key, focus)))
    }

    fun toggleArchived(key: SessionGroupKey) = mutableState.update { state ->
        val group = state.visibleGroups.orEmpty().firstOrNull { it.key == key && it.hasUnarchived }
            ?: return@update state
        state.copy(directoryArchiveVisibility = state.directoryArchiveVisibility + (key to !state.includesArchived(group)))
    }

    fun toggleLimit(key: SessionGroupKey) = mutableState.update { state ->
        if (state.visibleGroups.orEmpty().none { it.key == key }) state
        else state.copy(expandedLimitGroups = state.expandedLimitGroups.toggled(key))
    }

    suspend fun observe(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit): Unit =
        mounted.withLock {
            coroutineScope {
                launch { observeSummaries(onFailure) }
                val jobs = mutableMapOf<SessionGroupKey, Job>()
                val expansion = state.distinctUntilChanged { old, new ->
                    old.groups === new.groups &&
                        old.manualEnvironmentExpansion === new.manualEnvironmentExpansion &&
                        old.manualExpansion === new.manualExpansion &&
                        old.showArchivedDirectories == new.showArchivedDirectories &&
                        old.environmentArchiveVisibility === new.environmentArchiveVisibility
                }
                combine(expansion, focus) { state, focused ->
                    state.visibleGroups.orEmpty()
                        .filter { state.isExpanded(it.key, focused) }
                        .map { it.key }
                        .toSet()
                }.distinctUntilChanged().collect { expanded ->
                    // Retained pages can outlive their jobs, and focus can change between mounts.
                    (jobs.keys + state.value.pages.keys - expanded).forEach { key ->
                        jobs.remove(key)?.cancelAndJoin()
                        mutableState.update { it.copy(pages = it.pages - key) }
                    }
                    for (key in expanded) {
                        if (key !in jobs) jobs[key] = launch { observePage(key, onFailure) }
                    }
                }
            }
        }

    private suspend fun observeSummaries(onFailure: (Throwable) -> Unit): Unit = coroutineScope {
        val invalidations = invalidations(reads::getSessionGroupsNonceFlow, onFailure)
        invalidations.conflate().collect {
            report(onFailure) {
                val groups = reads.listSessionGroups().sortedWith(GroupOrder)
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(groups = groups) }
            }
        }
    }

    private suspend fun observePage(key: SessionGroupKey, onFailure: (Throwable) -> Unit): Unit = coroutineScope {
        val invalidations = invalidations(
            { reads.getSessionGroupNonceFlow(key.cwd, key.environmentId) },
            onFailure,
        )
        state.map { it.pageQuery(key) }.distinctUntilChanged().collectLatest { query ->
            if (query == null) return@collectLatest
            // Only a change in query parameters cancels a read. A burst of nonces
            // conflates to one follow-up read rather than starving an ongoing read.
            invalidations.conflate().collect {
                report(onFailure) {
                    val page = reads.listSessionsInGroup(key.cwd, query.includeArchived, query.limit, key.environmentId)
                    check(page.key == key) { "The catalog returned a page for a different group." }
                    currentCoroutineContext().ensureActive()
                    mutableState.update { state ->
                        if (state.pageQuery(key) == query) state.copy(pages = state.pages + (key to page))
                        else state
                    }
                }
            }
        }
    }

    private fun CoroutineScope.invalidations(
        source: () -> Flow<Long>, onFailure: (Throwable) -> Unit,
    ): Flow<Invalidation> {
        val initialEpoch = refreshEpoch.value
        val signalSeq = MutableStateFlow(0L)
        launch { report(onFailure) { source().collect { signalSeq.update { seq -> seq + 1L } } } }
        return combine(signalSeq, refreshEpoch) { seq, epoch ->
            if (seq > 0L || epoch != initialEpoch) Invalidation(seq, epoch) else null
        }.filterNotNull()
    }

    private suspend inline fun report(onFailure: (Throwable) -> Unit, work: () -> Unit) {
        try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onFailure(failure)
        }
    }
}

private data class Invalidation(val nonce: Long?, val refreshEpoch: Long)
private data class PageQuery(val includeArchived: Boolean, val limit: Int?)

private fun SessionGroupsState.pageQuery(key: SessionGroupKey) =
    visibleGroups?.firstOrNull { it.key == key }?.let { group ->
        PageQuery(includesArchived(group), if (key in expandedLimitGroups) null else 5)
    }

private fun <T> Set<T>.toggled(value: T): Set<T> = if (value in this) this - value else this + value

private val GroupOrder = compareBy<SessionGroupSummary> { it.cwd == null }
    .thenByDescending { it.latestUpdatedAt }
    .thenBy { it.environmentId }
    .thenBy { it.cwd }
