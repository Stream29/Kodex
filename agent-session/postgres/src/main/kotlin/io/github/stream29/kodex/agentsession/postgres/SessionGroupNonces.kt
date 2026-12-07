package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** Process-local monotonic invalidation counters for `(environmentId, cwd)` session group heads and observed pages. */
internal class SessionGroupNonces {
    private data class Snapshot(
        val epoch: Long = 0,
        val groupsEpoch: Long = 0,
        val pages: Map<SessionCatalogGroup, PageToken> = emptyMap(),
        val runningRows: Map<AgentId, SessionCatalogGroup> = emptyMap(),
        val runningGroups: Set<SessionCatalogGroup> = emptySet(),
    )

    private data class PageToken(val epoch: Long, val observers: Int)

    private val state = MutableStateFlow(Snapshot())
    val groups: Flow<Long> = state.map { it.groupsEpoch }.distinctUntilChanged()
    // Unlike heads, this includes row-only running changes within an already running group.
    val catalog: Flow<Long> = state.map { it.epoch }.distinctUntilChanged()

    fun group(
        cwd: String?,
        environmentId: String,
    ): Flow<Long> = group(
        SessionCatalogGroup(
            cwd = cwd,
            environmentId = environmentId.trim(),
        ),
    )

    fun group(group: SessionCatalogGroup): Flow<Long> = flow {
        state.update { snapshot ->
            val old = snapshot.pages[group] ?: PageToken(snapshot.epoch, 0)
            snapshot.copy(pages = snapshot.pages + (group to old.copy(observers = old.observers + 1)))
        }
        try {
            emitAll(state.map { it.pages.getValue(group).epoch }.distinctUntilChanged())
        } finally {
            state.update { snapshot ->
                val old = snapshot.pages.getValue(group)
                val pages = if (old.observers <= 1) {
                    snapshot.pages - group
                } else {
                    snapshot.pages + (group to old.copy(observers = old.observers - 1))
                }
                snapshot.copy(pages = pages)
            }
        }
    }

    /** Called after a normal write commits; invalidates heads and every affected old/new group key. */
    fun committed(affected: Set<SessionCatalogGroup>, running: Map<AgentId, SessionCatalogGroup>) {
        if (affected.isEmpty()) return
        state.update { before ->
            before.advance(mutatedGroups = affected, running = running, invalidateAllObservedPages = false)
        }
    }

    /**
     * A root turn transition always invalidates its row's observed page. Heads only refresh
     * when a group's aggregate running state changes.
     */
    fun runningChanged(running: Map<AgentId, SessionCatalogGroup>) {
        state.update { before ->
            before.advance(mutatedGroups = emptySet(), running = running, invalidateAllObservedPages = false)
        }
    }

    /** Called after canonical reread during server `resync()`; invalidates heads and ALL observed pages. */
    fun resynced(running: Map<AgentId, SessionCatalogGroup>) {
        state.update { before ->
            before.advance(mutatedGroups = emptySet(), running = running, invalidateAllObservedPages = true)
        }
    }

    private fun Snapshot.advance(
        mutatedGroups: Set<SessionCatalogGroup>,
        running: Map<AgentId, SessionCatalogGroup>,
        invalidateAllObservedPages: Boolean,
    ): Snapshot {
        val nextRunningGroups = running.values.toSet()
        val runningHeadDelta = (runningGroups - nextRunningGroups) + (nextRunningGroups - runningGroups)
        val headsChanged = invalidateAllObservedPages || mutatedGroups.isNotEmpty() || runningHeadDelta.isNotEmpty()
        val changedRowGroups = buildSet {
            addAll(mutatedGroups)
            addAll(runningHeadDelta)
            if (runningRows != running) {
                for (root in runningRows.keys + running.keys) {
                    if ((root in runningRows) == (root in running) && runningRows[root] == running[root]) continue
                    runningRows[root]?.let(::add)
                    running[root]?.let(::add)
                }
            }
        }
        val targetPages = if (invalidateAllObservedPages) pages.keys else changedRowGroups.filterTo(mutableSetOf()) { it in pages }
        if (!headsChanged && targetPages.isEmpty() && runningRows == running && runningGroups == nextRunningGroups) {
            return this
        }
        val next = epoch + 1
        return copy(
            epoch = next,
            groupsEpoch = if (headsChanged) next else groupsEpoch,
            pages = if (targetPages.isEmpty()) {
                pages
            } else {
                pages.toMutableMap().apply {
                    for (group in targetPages) {
                        val observers = get(group)?.observers ?: continue
                        put(group, PageToken(next, observers))
                    }
                }
            },
            runningRows = running,
            runningGroups = nextRunningGroups,
        )
    }
}
