package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createAgentSummaryStore(): AgentSummaryStore = MemorySummaries()

private class Slot(var base: AgentSummary, val born: Long) {
    var coreBatchSeq = born
    var extraBatchSeq = born
    var nameFloor = born
    var lifecycleFloor = born
    var runningFloor = born
    var incarnation: Any? = null
    var overlay: AgentSummary? = null
    var missing = false

    fun merge(row: AgentSummary, seq: Long) {
        val core = seq >= coreBatchSeq
        val extra = seq >= extraBatchSeq
        val old = base
        base = old.copy(
            rootAgentId = row.rootAgentId.takeIf { core || old.rootAgentId == null } ?: old.rootAgentId,
            parentAgentId = row.parentAgentId.takeIf { core || old.parentAgentId == null } ?: old.parentAgentId,
            name = row.name.takeIf { seq >= nameFloor && (core || old.name == null) } ?: old.name,
            lifecycle = row.lifecycle.takeIf { seq >= lifecycleFloor && (core || old.lifecycle == null) } ?: old.lifecycle,
            running = row.running.takeIf { seq >= runningFloor && (core || old.running == null) } ?: old.running,
            cwd = row.cwd.takeIf { core || old.cwd == null } ?: old.cwd,
            environmentId = row.environmentId.takeIf { core || old.environmentId == null } ?: old.environmentId,
            durablePosition = row.durablePosition.takeIf { core || old.durablePosition == null } ?: old.durablePosition,
            hasPendingAsk = row.hasPendingAsk.takeIf { core || old.hasPendingAsk == null } ?: old.hasPendingAsk,
            awaitingEvent = row.awaitingEvent.takeIf { core || old.awaitingEvent == null } ?: old.awaitingEvent,
            hasError = row.hasError.takeIf { core || old.hasError == null } ?: old.hasError,
            runnerKind = row.runnerKind.takeIf { extra || old.runnerKind == null } ?: old.runnerKind,
            clientConfigId = row.clientConfigId.takeIf { extra || old.clientConfigId == null } ?: old.clientConfigId,
            updatedAt = row.updatedAt.takeIf { extra || old.updatedAt == null } ?: old.updatedAt,
            createdAt = row.createdAt.takeIf { extra || old.createdAt == null } ?: old.createdAt,
            online = row.online.takeIf { extra || old.online == null } ?: old.online,
        )
        if (core) coreBatchSeq = seq
        if (extra && (row.runnerKind != null || row.updatedAt != null || row.createdAt != null || row.clientConfigId != null)) {
            extraBatchSeq = seq
        }
    }

    fun effective(): AgentSummary {
        val live = overlay ?: return base
        return base.copy(
            running = live.running ?: base.running,
            cwd = live.cwd ?: base.cwd, environmentId = live.environmentId ?: base.environmentId,
            runnerKind = live.runnerKind ?: base.runnerKind, clientConfigId = live.clientConfigId ?: base.clientConfigId,
            durablePosition = live.durablePosition ?: base.durablePosition,
            awaitingEvent = live.awaitingEvent ?: base.awaitingEvent, hasError = live.hasError ?: base.hasError,
            hasPendingAsk = live.hasPendingAsk?.takeIf { base.role == AgentTabRole.Root } ?: base.hasPendingAsk,
            updatedAt = live.updatedAt ?: base.updatedAt,
        )
    }
}

internal class MemorySummaries : AgentSummaryStore {
    private val lock = SynchronizedObject()
    private var globalSeq = 0L
    private val slots = mutableMapOf<AgentId, Slot>()
    private val tabs = mutableMapOf<Any, AgentId>()
    private val catalogs = mutableMapOf<Any, Set<AgentId>>()
    private val inFlight = mutableSetOf<Long>()
    private val deletedRoots = mutableMapOf<AgentId, Long>()
    internal val deletionCount get() = synchronized(lock) { deletedRoots.size }
    private val table = MutableStateFlow<Map<AgentId, AgentSummary>>(emptyMap())
    override val summaries = table.asStateFlow()

    private val observers = mutableSetOf<(Map<AgentId, AgentSummary>) -> Unit>()

    override fun subscribe(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable = synchronized(lock) {
        observer(table.value)
        observers.add(observer)
        AutoCloseable { synchronized(lock) { observers.remove(observer) } }
    }

    private fun publish(next: Map<AgentId, AgentSummary>) {
        if (table.value == next) return
        table.value = next
        var primary: Throwable? = null
        for (observer in observers.toList()) {
            try {
                observer(next)
            } catch (error: Throwable) {
                if (primary == null) primary = error else if (primary !== error) primary.addSuppressed(error)
            }
        }
        primary?.let { throw it }
    }

    private fun publish() {
        // Missing handles still own their title. Only direct parents are implicit owners.
        val retained = buildSet {
            addAll(tabs.values)
            tabs.values.mapNotNullTo(this) { slots[it]?.base?.parentAgentId?.value }
            catalogs.values.forEach { addAll(it) }
        }
        slots.keys.retainAll(retained)
        publish(slots.mapValues { it.value.effective() })
    }

    override fun openTab(owner: Any, seed: AgentSummary) = synchronized(lock) {
        tabs[owner] = seed.agentId
        val slot = slots.getOrPut(seed.agentId) { Slot(seed, ++globalSeq) }
        slot.missing = false
        publish()
    }

    override fun missing(owner: Any) = synchronized(lock) {
        tabs[owner]?.let { slots[it]?.missing = true }
        Unit
    }

    private fun detachTabLocked(owner: Any): Boolean {
        val id = tabs.remove(owner) ?: return false
        slots[id]?.let { slot ->
            if (slot.overlay?.running != null) slot.runningFloor = ++globalSeq
            slot.base = slot.effective()
            slot.overlay = null
            slot.incarnation = null
            slot.missing = false
        }
        return true
    }

    override fun closeTab(owner: Any) = synchronized(lock) {
        if (detachTabLocked(owner)) publish()
    }

    override fun closeTabs(owners: Collection<Any>) {
        if (owners.isEmpty()) return
        synchronized(lock) {
            var detached = false
            for (owner in owners) {
                if (detachTabLocked(owner)) detached = true
            }
            if (detached) publish()
        }
    }

    override fun bind(owner: Any, incarnation: Any) = synchronized(lock) {
        tabs[owner]?.let { slots[it]?.incarnation = incarnation }
        Unit
    }

    override fun live(owner: Any, incarnation: Any, fields: AgentSummary) = synchronized(lock) {
        if (tabs[owner] != fields.agentId) return@synchronized
        val slot = slots[fields.agentId] ?: return@synchronized
        if (slot.missing || slot.incarnation !== incarnation) return@synchronized
        val last = slot.overlay
        val next = if (fields.running != null && fields.cwd == null) {
            (last ?: AgentSummary(fields.agentId)).copy(running = fields.running)
        } else fields.copy(running = fields.running ?: last?.running, hasPendingAsk = fields.hasPendingAsk ?: last?.hasPendingAsk)
        if (last != next) {
            slot.overlay = next
            val effective = slot.effective()
            if (table.value[fields.agentId] != effective) publish(table.value + (fields.agentId to effective))
        }
    }

    override fun rename(id: AgentId, name: String) = synchronized(lock) {
        val slot = slots[id] ?: return@synchronized
        slot.base = slot.base.copy(name = Known(name))
        slot.nameFloor = ++globalSeq
        publish()
    }

    override fun lifecycle(id: AgentId, lifecycle: SessionLifecycle) = synchronized(lock) {
        val slot = slots[id] ?: return@synchronized
        slot.base = slot.base.copy(lifecycle = Known(lifecycle))
        slot.lifecycleFloor = ++globalSeq
        publish()
    }

    override fun deleteRoot(id: AgentId): Set<AgentId> = synchronized(lock) {
        if (inFlight.isNotEmpty()) deletedRoots[id] = ++globalSeq
        val removed = slots.filter { (key, slot) -> key == id || slot.base.rootAgentId == id }.keys
        catalogs.keys.toList().forEach { catalogs[it] = catalogs.getValue(it) - removed }
        removed.forEach { slots[it]?.missing = true }
        publish()
        removed
    }

    override fun releaseCatalog(owner: Any) = synchronized(lock) {
        catalogs.remove(owner)
        publish()
    }

    override fun beginRead(): SummaryRead = synchronized(lock) {
        val seq = ++globalSeq
        inFlight.add(seq)
        object : SummaryRead {
            override val startSeq = seq
            override fun commit(rows: List<AgentSummary>, catalog: Any?, missing: Set<AgentId>, retained: Set<AgentId>): Set<AgentId> = synchronized(lock) {
                if (seq !in inFlight) return@synchronized emptySet<AgentId>()
                val accepted = mutableSetOf<AgentId>()
                for (row in rows) {
                    val id = row.agentId
                    if (id in missing || seq < (deletedRoots[row.rootAgentId ?: id] ?: 0L)) continue
                    val slot = slots.getOrPut(id) { Slot(AgentSummary(id), 0L) }
                    if (slot.missing || seq < slot.born) continue
                    slot.merge(row, seq)
                    accepted += id
                }
                if (catalog != null) {
                    val reused = catalogs[catalog].orEmpty().intersect(retained)
                    catalogs[catalog] = accepted + reused
                }
                publish()
                accepted
            }
            override fun close() = synchronized(lock) {
                inFlight.remove(seq)
                val oldest = inFlight.minOrNull() ?: Long.MAX_VALUE
                deletedRoots.keys.removeAll { deletedRoots.getValue(it) <= oldest }
                Unit
            }
        }
    }
}
