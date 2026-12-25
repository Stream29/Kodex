package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createAgentSummaryStore(): AgentSummaryStore = MemorySummaries()

public actual fun createAgentSummaryStore(onObserverFailure: (Throwable) -> Unit): AgentSummaryStore =
    MemorySummaries(onObserverFailure)

private class Slot(var base: AgentSummary, val born: Long) {
    var coreBatchSeq = born
    var extraBatchSeq = born
    var updatedAtSeq = born
    var nameFloor = born
    var lifecycleFloor = born
    var runningFloor = born
    var incarnation: Any? = null
    var overlay: AgentSummary? = null
    var missing = false
        private set

    fun markMissing(): Boolean {
        if (missing) return false
        base = effective(detaching = true).copy(
            running = null,
            durablePosition = null,
            awaitingEvent = null,
            hasPendingAsk = null,
            hasError = null,
        )
        overlay = null
        incarnation = null
        missing = true
        return true
    }

    fun merge(row: AgentSummary, seq: Long) {
        val core = seq >= coreBatchSeq
        val extra = seq >= extraBatchSeq
        val activity = row.updatedAt.takeIf { seq >= updatedAtSeq }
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
            updatedAt = activity ?: old.updatedAt,
            createdAt = row.createdAt.takeIf { extra || old.createdAt == null } ?: old.createdAt,
            online = row.online.takeIf { extra || old.online == null } ?: old.online,
        )
        if (core) coreBatchSeq = seq
        if (activity != null) updatedAtSeq = seq
        if (extra && (row.runnerKind != null || row.updatedAt != null || row.createdAt != null || row.clientConfigId != null)) {
            extraBatchSeq = seq
        }
    }

    fun effective(detaching: Boolean = false): AgentSummary {
        val live = overlay ?: return base
        return base.copy(
            running = live.running ?: base.running,
            cwd = live.cwd ?: base.cwd, environmentId = live.environmentId ?: base.environmentId,
            runnerKind = live.runnerKind ?: base.runnerKind, clientConfigId = live.clientConfigId ?: base.clientConfigId,
            durablePosition = live.durablePosition ?: base.durablePosition,
            awaitingEvent = live.awaitingEvent ?: base.awaitingEvent, hasError = live.hasError ?: base.hasError,
            hasPendingAsk = live.hasPendingAsk?.takeIf { base.role == AgentTabRole.Root } ?: base.hasPendingAsk,
            updatedAt = if (detaching) base.updatedAt else live.updatedAt ?: base.updatedAt,
        )
    }
}

internal class MemorySummaries(private val onObserverFailure: ((Throwable) -> Unit)? = null) : AgentSummaryStore {
    private val lock = SynchronizedObject()
    private var globalSeq = 0L
    private val slots = mutableMapOf<AgentId, Slot>()
    private val tabs = mutableMapOf<Any, AgentId>()
    private val catalogs = mutableMapOf<Any, Set<AgentId>>()
    private val inFlight = mutableSetOf<Long>()
    private val deletedRoots = mutableMapOf<AgentId, Long>()
    // Outlives eviction: an older catalog read must not recreate a missing ID before reopen.
    private val missingFloor = mutableMapOf<AgentId, Long>()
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
        val failure = primary ?: return
        val report = onObserverFailure ?: throw failure
        try {
            report(failure)
        } catch (secondary: Throwable) {
            if (secondary !== failure) failure.addSuppressed(secondary)
            throw failure
        }
    }

    private fun publishSlot(slot: Slot) {
        val next = slot.effective()
        if (table.value[next.agentId] != next) publish(table.value + (next.agentId to next))
    }

    private fun publish() {
        // Missing handles still own their title. Only direct parents are implicit owners.
        val retained = buildSet {
            addAll(tabs.values)
            tabs.values.mapNotNullTo(this) { slots[it]?.base?.parentAgentId?.value }
            catalogs.values.forEach { addAll(it) }
        }
        slots.entries.removeAll { (id, slot) ->
            if (id in retained) return@removeAll false
            if (slot.missing && inFlight.isNotEmpty()) missingFloor[id] = ++globalSeq
            true
        }
        publish(slots.mapValues { it.value.effective() })
    }

    private fun replaceMissing(slot: Slot) {
        val id = slot.base.agentId
        val replacement = Slot(slot.base, ++globalSeq)
        slots[id] = replacement
        if (inFlight.isNotEmpty()) missingFloor[id] = replacement.born
    }

    override fun openTab(owner: Any, seed: AgentSummary) = synchronized(lock) {
        tabs[owner] = seed.agentId
        val slot = slots.getOrPut(seed.agentId) { Slot(seed, ++globalSeq) }
        if (slot.missing) replaceMissing(slot)
        publish()
    }

    override fun missing(owner: Any) = synchronized(lock) {
        val id = tabs[owner] ?: return@synchronized
        val slot = slots[id] ?: return@synchronized
        if (slot.markMissing()) publishSlot(slot)
    }

    private fun detachTabLocked(owner: Any): Boolean {
        val id = tabs.remove(owner) ?: return false
        slots[id]?.let { slot ->
            if (slot.missing) {
                replaceMissing(slot)
                return true
            }
            if (slot.overlay?.running != null) slot.runningFloor = ++globalSeq
            slot.base = slot.effective(detaching = true)
            slot.overlay = null
            slot.incarnation = null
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
        val id = tabs[owner] ?: return@synchronized
        val slot = slots[id] ?: return@synchronized
        if (!slot.missing) slot.incarnation = incarnation
    }

    override fun live(owner: Any, incarnation: Any, fields: AgentSummary) = synchronized(lock) {
        if (tabs[owner] != fields.agentId) return@synchronized
        val slot = slots[fields.agentId] ?: return@synchronized
        if (slot.missing || slot.incarnation !== incarnation) return@synchronized
        // Even an equal Core supersedes reads started before this delivery.
        if (fields.updatedAt != null) {
            slot.base = slot.base.copy(updatedAt = fields.updatedAt)
            slot.updatedAtSeq = ++globalSeq
        }
        val last = slot.overlay
        val next = if (fields.running != null && fields.cwd == null && fields.updatedAt == null) {
            (last ?: AgentSummary(fields.agentId)).copy(running = fields.running)
        } else fields.copy(
            running = fields.running ?: last?.running,
            hasPendingAsk = fields.hasPendingAsk ?: last?.hasPendingAsk,
            updatedAt = fields.updatedAt ?: slot.base.updatedAt,
        )
        if (last != next) {
            slot.overlay = next
            publishSlot(slot)
        }
    }

    override fun deleteRoot(id: AgentId): Set<AgentId> = synchronized(lock) {
        if (inFlight.isNotEmpty()) deletedRoots[id] = ++globalSeq
        val removed = slots.filter { (key, slot) -> key == id || slot.base.rootAgentId == id }.keys
        val owners = catalogs.keys.toList()
        owners.forEach { catalogs[it] = catalogs.getValue(it) - removed }
        removed.forEach { slots.getValue(it).markMissing() }
        // Publishing a group can synchronously release another catalog.
        for (owner in owners) {
            if (owner is TasksCatalog && owner in catalogs && owner.ownerActive) owner.removeRoot(id)
        }
        publish()
        removed
    }

    override fun holdsCatalogSummaries(owner: Any, ids: Collection<AgentId>): Boolean = synchronized(lock) {
        val held = catalogs[owner] ?: return@synchronized false
        ids.all { it in held && slots[it]?.missing == false }
    }

    override fun releaseCatalog(owner: Any) = synchronized(lock) {
        catalogs.remove(owner)
        publish()
    }

    override fun beginRead(): SummaryRead = synchronized(lock) {
        val seq = ++globalSeq
        inFlight.add(seq)
        ReadTicket(seq)
    }

    internal inner class ReadTicket(override val startSeq: Long) : SummaryRead {
        private fun deleted(root: AgentId): Boolean = startSeq < (deletedRoots[root] ?: 0L)

        private fun confirm(id: AgentId, update: (Slot) -> Unit) = synchronized(lock) {
            if (startSeq !in inFlight || startSeq < (missingFloor[id] ?: 0L)) return@synchronized
            val slot = slots[id] ?: return@synchronized
            // Ordinary eviction and reload do not invalidate a successful command.
            if (slot.missing || deleted(slot.base.rootAgentId ?: id)) return@synchronized
            update(slot)
            publishSlot(slot)
        }

        override fun rename(id: AgentId, name: String) = confirm(id) { slot ->
            slot.base = slot.base.copy(name = Known(name))
            slot.nameFloor = ++globalSeq
        }

        override fun lifecycle(id: AgentId, lifecycle: SessionLifecycle) = confirm(id) { slot ->
            slot.base = slot.base.copy(lifecycle = Known(lifecycle))
            slot.lifecycleFloor = ++globalSeq
        }

        override fun commit(
            rows: List<AgentSummary>, catalog: Any?, missing: Set<AgentId>, retained: Set<AgentId>,
        ): Set<AgentId> = synchronized(lock) {
            if (startSeq !in inFlight) emptySet() else commitLocked(rows, catalog, missing, retained)
        }

        private fun commitLocked(
            rows: List<AgentSummary>, catalog: Any?, missing: Set<AgentId>, retained: Set<AgentId>,
        ): Set<AgentId> {
            val accepted = mutableSetOf<AgentId>()
            for (row in rows) {
                val id = row.agentId
                if (id in missing || startSeq < (missingFloor[id] ?: 0L) || deleted(row.rootAgentId ?: id)) continue
                val slot = slots.getOrPut(id) { Slot(AgentSummary(id), 0L) }
                if (slot.missing || startSeq < slot.born) continue
                slot.merge(row, startSeq)
                accepted += id
            }
            if (catalog != null) {
                val reused = catalogs[catalog].orEmpty().intersect(retained)
                catalogs[catalog] = accepted + reused
            }
            publish()
            return accepted
        }

        internal fun commitTasks(
            catalog: TasksCatalog, job: Job, query: UnifiedTasksQuery, rows: List<AgentSummary>,
            groups: List<TaskSessionGroup>, hiddenIdleCount: Int,
        ): TasksPublication = synchronized(lock) {
            if (startSeq !in inFlight || !job.isActive || !catalog.ownerActive) return@synchronized TasksPublication.Inactive
            if (!catalog.matches(query)) return@synchronized TasksPublication.QueryChanged
            commitLocked(rows, catalog, emptySet(), emptySet())
            // Notifications may have deleted roots or released the owner. A mere query switch
            // does not split an already admitted summary/structure publication.
            if (startSeq !in inFlight || catalog !in catalogs || !catalog.ownerActive) return@synchronized TasksPublication.Inactive
            val current = if (deletedRoots.isEmpty()) groups else groups.withoutDeletedRoots { deleted(it) }
            catalog.publishGroups(current, hiddenIdleCount)
            TasksPublication.Published
        }

        override fun close() = synchronized(lock) {
            inFlight.remove(startSeq)
            val oldest = inFlight.minOrNull() ?: Long.MAX_VALUE
            deletedRoots.keys.removeAll { deletedRoots.getValue(it) <= oldest }
            missingFloor.keys.removeAll { missingFloor.getValue(it) <= oldest }
            Unit
        }
    }
}
