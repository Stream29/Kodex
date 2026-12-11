package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock

private val stoppedEdge = Regex("""agent:[0-9]+:turn:[0-9]+:stopped""")

/** Process-local first-winner router. The fixture host drives deadlines with [fireDue]. */
public class InMemorySessionEventRouter internal constructor(
    private val store: Store,
    private val turns: TurnStore,
    private val clock: Clock,
) : EventRouter {
    internal class Store {
        val mutex = Mutex()
        val groups = MutableStateFlow<Map<String, Group>>(emptyMap())
        val events = linkedMapOf<String, EventSelection.Won.Event>()
    }

    internal data class Group(val request: EventSelectionRequest, val selection: EventSelection)

    public override suspend fun await(request: EventSelectionRequest): EventSelection = store.mutex.withLock {
        expire()
        store.groups.value[request.groupId]?.let {
            if (it.request != request) {
                val fixedKeys = request.eventKeys.filterNot(stoppedEdge::matches).toSet()
                val previousFixedKeys = it.request.eventKeys.filterNot(stoppedEdge::matches).toSet()
                require(it.request.copy(eventKeys = request.eventKeys) == request && fixedKeys == previousFixedKeys) {
                    "Select group ${request.groupId} already has a different request."
                }
                // A stopped-edge wake is a level recheck, not a winner. A later lease can move
                // that subscription to the next turn without reopening a terminal selection.
                if (it.selection == EventSelection.Pending) {
                    store.groups.value += request.groupId to it.copy(request = request)
                }
            }
            return@withLock it.selection
        }
        if (request.expiresAt?.let { it <= clock.now() } == true) return@withLock EventSelection.Cancelled
        // Already-ready registration can be consumed by the caller without another wake.
        val winner = request.eventKeys.sorted().firstNotNullOfOrNull { key ->
            store.events[key].takeUnless { stoppedEdge.matches(key) }
        }
            ?: if (due(request)) EventSelection.Won.Timeout else EventSelection.Pending
        store.groups.value += request.groupId to Group(request, winner)
        winner
    }

    public override fun observe(groupId: String): Flow<EventSelection?> =
        store.groups.map { it[groupId]?.selection }.distinctUntilChanged()

    public override suspend fun emit(key: String, payload: JsonElement): Unit = store.mutex.withLock {
        expire()
        if (key in store.events) return@withLock
        val event = EventSelection.Won.Event(key, payload)
        store.events[key] = event
        if (stoppedEdge.matches(key)) {
            for ((id, group) in store.groups.value) {
                if (group.selection == EventSelection.Pending && key in group.request.eventKeys) {
                    group.request.target?.let { wake(it, "event:$id:$key") }
                }
            }
        } else {
            settle({ key in it.eventKeys }, event)
        }
    }

    public suspend fun fireDue(): Unit = store.mutex.withLock {
        expire()
        settle(::due, EventSelection.Won.Timeout)
    }

    private fun expire() {
        val now = clock.now()
        store.groups.value = store.groups.value.filterValues { it.request.expiresAt?.let { at -> at > now } != false }
    }

    private fun due(request: EventSelectionRequest): Boolean = request.timeoutAt?.let { it <= clock.now() } == true

    private suspend fun settle(matches: (EventSelectionRequest) -> Boolean, winner: EventSelection.Won) {
        for ((id, group) in store.groups.value) {
            if (group.selection != EventSelection.Pending || !matches(group.request)) continue
            store.groups.value += id to group.copy(selection = winner)
            group.request.target?.let { wake(it, "event:$id") }
        }
    }

    private suspend fun wake(target: AwaitTarget, commandId: String) {
        turns.enqueueControl(target.agentId, TurnControl.Resume(commandId, target.revertClock))
    }

    public override suspend fun cancelWaitersForAgent(agentId: AgentId, target: AwaitTarget?) {
        require(target == null || target.agentId == agentId)
        cancel { it.agentId == agentId && (target == null || it == target) }
    }

    internal suspend fun cancelGeneration(agentId: AgentId, revertClock: RevertClock) =
        cancel { it.agentId == agentId && it.revertClock == revertClock }

    internal suspend fun cancelPending(agentId: AgentId, revertClock: RevertClock, callId: String) =
        cancelWaitersForAgent(agentId, AwaitTarget(agentId, revertClock, callId))

    private suspend fun cancel(matches: (AwaitTarget) -> Boolean): Unit = store.mutex.withLock {
        store.groups.value = store.groups.value.mapValues { (_, group) ->
            if (group.selection == EventSelection.Pending && group.request.target?.let(matches) == true) {
                group.copy(selection = EventSelection.Cancelled)
            } else group
        }
    }
}
