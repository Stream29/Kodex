package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** One repository's process-local invalidations, independent of durable `(environmentId, cwd)` group nonces. */
internal class SessionGroupNonces(initialNonces: Map<SessionCatalogGroup, Long>) {
    private data class Snapshot(
        val epoch: Long = 0,
        val groupsEpoch: Long = 0,
        val pages: Map<SessionCatalogGroup, PageToken> = emptyMap(),
        val nonces: Map<SessionCatalogGroup, Long>,
        val runningRows: Map<AgentId, SessionCatalogGroup> = emptyMap(),
        val runningGroups: Set<SessionCatalogGroup> = emptySet(),
    )

    private data class PageToken(val epoch: Long, val observers: Int)

    private val state = MutableStateFlow(Snapshot(nonces = initialNonces))
    val groups: Flow<Long> = state.map { it.groupsEpoch }.distinctUntilChanged()

    fun group(
        cwd: String?,
        environmentId: String = DefaultSessionEnvironmentId,
    ): Flow<Long> = group(
        SessionCatalogGroup(
            cwd = cwd,
            environmentId = environmentId.trim().ifEmpty { DefaultSessionEnvironmentId },
        ),
    )

    fun group(group: SessionCatalogGroup): Flow<Long> = flow {
        state.update { snapshot ->
            val old = snapshot.pages[group] ?: PageToken(0, 0)
            snapshot.copy(pages = snapshot.pages + (group to old.copy(observers = old.observers + 1)))
        }
        try {
            emitAll(state.map { it.pages.getValue(group).epoch }.distinctUntilChanged())
        } finally {
            state.update { snapshot ->
                val old = snapshot.pages.getValue(group)
                val pages = if (old.observers == 1 && group !in snapshot.nonces) {
                    snapshot.pages - group
                } else {
                    snapshot.pages + (group to old.copy(observers = old.observers - 1))
                }
                snapshot.copy(pages = pages)
            }
        }
    }

    /** Called after commit while the new inventory and root-to-group mapping are synchronized. */
    fun committed(affected: Map<SessionCatalogGroup, Long?>, running: Map<AgentId, SessionCatalogGroup>) {
        state.update { before ->
            val nonces = before.nonces.toMutableMap()
            for ((group, nonce) in affected) {
                if (nonce == null) nonces.remove(group) else nonces[group] = nonce
            }
            before.advance(nonces, affected.keys, running, invalidateRows = true)
        }
    }

    /**
     * A root turn transition always invalidates its row. The headers only need refreshing if a
     * group's aggregate running state changed. Neither action touches durable nonces.
     */
    fun runningChanged(running: Map<AgentId, SessionCatalogGroup>) {
        state.update { it.advance(it.nonces, emptySet(), running, invalidateRows = true) }
    }

    /** A remote signal is a hint, not a mutation. Invalidate only differences found in PG or the running projection. */
    fun reconcile(nonces: Map<SessionCatalogGroup, Long>, running: Map<AgentId, SessionCatalogGroup>) {
        state.update { before ->
            val candidates = before.nonces.keys + nonces.keys
            before.advance(nonces, candidates, running, invalidateRows = false)
        }
    }

    private fun Snapshot.advance(
        durable: Map<SessionCatalogGroup, Long>,
        candidates: Set<SessionCatalogGroup>,
        running: Map<AgentId, SessionCatalogGroup>,
        invalidateRows: Boolean,
    ): Snapshot {
        val nextRunningGroups = running.values.toSet()
        val changedHeads = (candidates.filter { nonces[it] != durable[it] } +
            runningGroups.filterNot { it in nextRunningGroups } +
            nextRunningGroups.filterNot { it in runningGroups }).toSet()
        val affected = buildSet {
            addAll(changedHeads)
            if (invalidateRows && runningRows != running) {
                for (root in runningRows.keys + running.keys) {
                    if ((root in runningRows) == (root in running) && runningRows[root] == running[root]) continue
                    runningRows[root]?.let(::add)
                    running[root]?.let(::add)
                }
            }
        }
        if (affected.isEmpty()) return this
        val next = epoch + 1
        return copy(
            epoch = next,
            groupsEpoch = if (changedHeads.isNotEmpty()) next else groupsEpoch,
            pages = pages.toMutableMap().apply {
                for (group in affected) {
                    val observers = get(group)?.observers ?: 0
                    if (group in durable || observers > 0) put(group, PageToken(next, observers)) else remove(group)
                }
            },
            nonces = durable,
            runningRows = if (invalidateRows) running else runningRows,
            runningGroups = nextRunningGroups,
        )
    }
}
