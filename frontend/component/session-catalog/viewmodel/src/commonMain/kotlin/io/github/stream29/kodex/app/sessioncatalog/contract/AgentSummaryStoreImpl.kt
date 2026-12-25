package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.reflect.KMutableProperty1

public actual fun createAgentSummaryStore(): AgentSummaryStore = MemorySummaries()

public actual fun createAgentSummaryStore(onObserverFailure: (Throwable) -> Unit): AgentSummaryStore =
    MemorySummaries(onObserverFailure)

private class Slot(var base: AgentSummary, val born: Long) {
    var coreBatchSeq = born
    var extraBatchSeq = born
    var updatedAtSeq = born
    var nameOrder = SummaryOrder(born)
    var lifecycleOrder = SummaryOrder(born)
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

    fun merge(row: AgentSummary, seq: Long, now: Long) {
        val core = seq >= coreBatchSeq
        val extra = seq >= extraBatchSeq
        val activity = row.updatedAt.takeIf { seq >= updatedAtSeq }
        val name = nameOrder.read(row.name, seq, now)
        val lifecycle = lifecycleOrder.read(row.lifecycle, seq, now)
        val old = base
        base = old.copy(
            rootAgentId = row.rootAgentId.takeIf { core || old.rootAgentId == null } ?: old.rootAgentId,
            parentAgentId = row.parentAgentId.takeIf { core || old.parentAgentId == null } ?: old.parentAgentId,
            name = name?.value ?: old.name,
            lifecycle = lifecycle?.value ?: old.lifecycle,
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
        if (name != null) nameOrder = name.order
        if (lifecycle != null) lifecycleOrder = lifecycle.order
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

// Eviction can replace the snapshot but must never extend the confirmation's lifetime.
private class Protection<T : Any>(
    val cutoff: Long,
    val root: AgentId,
    var snapshot: SummaryObservation<Known<T>>,
)

private class Protections {
    var name: Protection<String>? = null
    var lifecycle: Protection<SessionLifecycle>? = null

    fun expireBefore(oldest: Long): Boolean {
        if (name?.let { it.cutoff < oldest } == true) name = null
        if (lifecycle?.let { it.cutoff < oldest } == true) lifecycle = null
        return name == null && lifecycle == null
    }
}

// Keep the field's type across base, temporary protection and single-field G121 delivery.
private class Field<T : Any>(
    val value: (AgentSummary) -> Known<T>?,
    val order: KMutableProperty1<Slot, SummaryOrder>,
    val protection: KMutableProperty1<Protections, Protection<T>?>,
    val replace: (AgentSummary, Known<T>) -> AgentSummary,
    val extract: (TabLookup.Found) -> Known<T>?,
) {
    fun write(slot: Slot, observation: SummaryObservation<Known<T>>) {
        slot.base = replace(slot.base, observation.value)
        order.set(slot, observation.order)
    }

    fun save(slot: Slot, protections: Protections) {
        val item = protection.get(protections) ?: return
        val supplied = value(slot.base) ?: return
        val current = order.get(slot)
        if (current.floor >= item.snapshot.order.floor) item.snapshot = SummaryObservation(supplied, current)
    }
}

private val Name = Field(
    AgentSummary::name, Slot::nameOrder, Protections::name,
    { base, name -> base.copy(name = name) }, { Known(it.name) },
)
private val Lifecycle = Field(
    AgentSummary::lifecycle, Slot::lifecycleOrder, Protections::lifecycle,
    { base, lifecycle -> base.copy(lifecycle = lifecycle) },
    { if (it.rootAgentId == it.agentId && it.lifecycle != null) Known(it.lifecycle) else null },
)

internal class MemorySummaries(private val onObserverFailure: ((Throwable) -> Unit)? = null) : AgentSummaryStore {
    private val lock = SynchronizedObject()
    private var globalSeq = 0L
    private val slots = mutableMapOf<AgentId, Slot>()
    private val tabs = mutableMapOf<Any, AgentId>()
    private val catalogs = mutableMapOf<Any, Set<AgentId>>()
    private val inFlight = mutableSetOf<Long>()
    private val protections = mutableMapOf<AgentId, Protections>()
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
            if (slot.missing) {
                if (inFlight.isNotEmpty()) missingFloor[id] = ++globalSeq
            } else protections[id]?.let {
                Name.save(slot, it)
                Lifecycle.save(slot, it)
            }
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

    private fun registerTabLocked(owner: Any, seed: AgentSummary) {
        tabs[owner] = seed.agentId
        val slot = slots.getOrPut(seed.agentId) { Slot(seed, ++globalSeq) }
        if (slot.missing) replaceMissing(slot)
    }

    override fun openTab(owner: Any, seed: AgentSummary) = synchronized(lock) {
        registerTabLocked(owner, seed)
        publish()
    }

    override fun openTabs(entries: List<Pair<Any, AgentSummary>>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            for ((owner, seed) in entries) registerTabLocked(owner, seed)
            publish()
        }
    }

    override fun missing(owner: Any) = synchronized(lock) {
        val id = tabs[owner] ?: return@synchronized
        val slot = slots[id] ?: return@synchronized
        if (slot.markMissing()) {
            protections.remove(id)
            publishSlot(slot)
        }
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
        protections.entries.removeAll { (key, fields) -> key == id || key in removed || fields.name?.root == id }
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

    private fun revoked(id: AgentId, root: AgentId?, start: Long): Boolean =
        start < (missingFloor[id] ?: 0L) || start < (deletedRoots[id] ?: 0L) ||
            (root != null && start < (deletedRoots[root] ?: 0L))

    private fun cleanLocked() {
        val oldest = inFlight.minOrNull() ?: Long.MAX_VALUE
        deletedRoots.keys.removeAll { deletedRoots.getValue(it) <= oldest }
        missingFloor.keys.removeAll { missingFloor.getValue(it) <= oldest }
        // A repair itself has start == cutoff and can outlive every earlier ticket.
        protections.entries.removeAll { it.value.expireBefore(oldest) }
    }

    private fun closeLocked(seq: Long) {
        if (inFlight.remove(seq)) cleanLocked()
    }

    private inner class RepairTicket<T : Any>(
        val seq: Long, val id: AgentId, val root: AgentId?, val field: Field<T>,
    ) : SummaryRepair {
        init { inFlight.add(seq) }

        override fun accept(found: TabLookup.Found): Boolean = synchronized(lock) {
            if (!inFlight.remove(seq)) return@synchronized true
            try {
                deliver(found)
            } finally {
                cleanLocked()
            }
        }

        private fun deliver(found: TabLookup.Found): Boolean {
            val slot = slots[id]
            val actual = found.rootAgentId
            val current = slot?.base?.rootAgentId
            val saved = protections[id]?.let(field.protection::get)
            if (found.agentId != id || (actual == id) != (found.parentAgentId == null) ||
                found.parentAgentId == id || (root != null && root != actual) ||
                (current != null && current != actual) || (saved != null && saved.root != actual)
            ) return false
            val supplied = field.extract(found) ?: return false
            if (slot?.missing == true || revoked(id, actual, seq)) return true
            if (root == null) {
                // No identity at send or confirmation: only a real read into the original generation.
                if (slot == null || slot.born > seq) return true
            } else if (saved?.cutoff != seq) return true

            val order = if (slot != null && (root == null || field.value(slot.base) != null)) {
                field.order.get(slot)
            } else checkNotNull(saved).snapshot.order
            val observation = order.read(supplied, seq, globalSeq) ?: return true
            if (root != null) checkNotNull(saved).snapshot = observation
            if (slot != null && slot.born <= seq) {
                field.write(slot, observation)
                publishSlot(slot)
            }
            return true
        }

        override fun close() = synchronized(lock) { closeLocked(seq) }
    }

    internal inner class ReadTicket(override val startSeq: Long) : SummaryRead {
        private fun deleted(root: AgentId): Boolean = startSeq < (deletedRoots[root] ?: 0L)

        private fun <T : Any> confirm(
            id: AgentId, rootAtStart: AgentId?, field: Field<T>, receipt: Known<T>,
        ): SummaryRepair? = synchronized(lock) {
            val slot = slots[id] ?: return@synchronized null
            val saved = protections[id]?.let(field.protection::get)
            val current = slot.base.rootAgentId
            val root = rootAtStart ?: current ?: saved?.root
            if ((current != null && current != root) || (saved != null && saved.root != root)) return@synchronized null
            if (startSeq !in inFlight || slot.missing || revoked(id, root, startSeq)) return@synchronized null
            // A child may have lost its root on eviction. Never infer ownership from its ID.
            if (root == null) return@synchronized RepairTicket(++globalSeq, id, null, field)

            val visible = field.value(slot.base)
            val fallback = if (visible == null) saved?.snapshot else null
            val order = fallback?.order ?: field.order.get(slot)
            val result = order.confirm(visible ?: fallback?.value, receipt, startSeq, inFlight.size > 1, ++globalSeq)
            val cutoff = result.observation.order.floor
            if (fallback != null && result.conflict) {
                // Fence reads of the new seed without exposing a value belonging to the old slot.
                field.order.set(slot, result.observation.order)
            } else field.write(slot, result.observation)
            field.protection.set(protections.getOrPut(id, ::Protections), Protection(cutoff, root, result.observation))
            val repair = if (result.repair) RepairTicket(cutoff, id, root, field) else null
            try {
                publishSlot(slot)
                repair
            } catch (failure: Throwable) {
                if (repair != null) closeLocked(cutoff)
                throw failure
            }
        }

        override fun rename(id: AgentId, name: String, rootAtStart: AgentId?): SummaryRepair? =
            confirm(id, rootAtStart, Name, Known(name))

        override fun lifecycle(id: AgentId, lifecycle: SessionLifecycle): SummaryRepair? =
            confirm(id, id, Lifecycle, Known(lifecycle))

        override fun commit(
            rows: List<AgentSummary>, catalog: Any?, missing: Set<AgentId>, retained: Set<AgentId>,
        ): Set<AgentId> = synchronized(lock) {
            if (startSeq !in inFlight) emptySet() else commitLocked(rows, catalog, missing, retained)
        }

        override fun commitPage(catalog: Any, rows: List<AgentSummary>): Boolean = synchronized(lock) {
            // Preflight under the same lock: even replacing catalog ownership would evict old rows.
            if (startSeq !in inFlight || !rows.all(::admissible)) return@synchronized false
            val accepted = commitLocked(rows, catalog, emptySet(), emptySet())
            // Synchronous observers may have released this catalog or deleted a root.
            catalogs[catalog] == accepted && accepted.all { slots[it]?.missing == false }
        }

        private fun admissible(row: AgentSummary): Boolean {
            val id = row.agentId
            if (startSeq < (missingFloor[id] ?: 0L) || deleted(row.rootAgentId ?: id)) return false
            val slot = slots[id] ?: return true
            return !slot.missing && startSeq >= slot.born
        }

        private fun commitLocked(
            rows: List<AgentSummary>, catalog: Any?, missing: Set<AgentId>, retained: Set<AgentId>,
        ): Set<AgentId> {
            val accepted = mutableSetOf<AgentId>()
            for (row in rows) {
                val id = row.agentId
                if (id in missing || !admissible(row)) continue
                val slot = slots.getOrPut(id) {
                    val restored = Slot(AgentSummary(id), 0L)
                    protections[id]?.let { fields ->
                        fields.name?.let { Name.write(restored, it.snapshot) }
                        fields.lifecycle?.let { Lifecycle.write(restored, it.snapshot) }
                    }
                    restored
                }
                slot.merge(row, startSeq, globalSeq)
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

        override fun close() = synchronized(lock) { closeLocked(startSeq) }
    }
}
