package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlin.time.Instant

/** Scoped to the persisted pending call, not to an active Turn lease. */
public data class AwaitTarget(
    public val agentId: AgentId,
    public val revertClock: RevertClock,
    public val pendingCallId: String,
)

public data class EventSelectionRequest(
    public val groupId: String,
    public val eventKeys: Set<String>,
    public val timeoutAt: Instant?,
    /** Null for a wait consumed by an external client rather than an Agent. */
    public val target: AwaitTarget?,
    public val expiresAt: Instant? = null,
) {
    init {
        require(eventKeys.isNotEmpty() || timeoutAt != null)
    }
}

public sealed interface EventSelection {
    public data object Pending : EventSelection
    public data object Cancelled : EventSelection

    public sealed interface Won : EventSelection {
        public data class Event(public val key: String, public val payload: JsonElement) : Won
        public data object Timeout : Won
    }
}

/**
 * Durable, first-winner event selection. When used by an existing durable mutation (for example
 * answering an AskUser or reverting), call the transaction-bound port for that same transaction.
 * Implementations lock event keys, then select groups, then waiter IDs, each in ascending order.
 */
public interface EventRouter {
    /** Registers a select group atomically, or returns the original group's state on identical retry. */
    public suspend fun await(request: EventSelectionRequest): EventSelection

    /** Observes the durable current selection then its terminal transition; null means missing or expired. */
    public fun observe(groupId: String): Flow<EventSelection?>

    /**
     * Records a monotonic event and settles matching groups with a first-winner CAS. For Agent
     * groups, the result, waiter removal, and wakeup outbox insertion share one transaction.
     */
    public suspend fun emit(key: String, payload: JsonElement)

    /**
     * Cancels matching pending groups, never an already won group. Null [target] selects all pending
     * groups for this Agent; otherwise [target] must belong to [agentId].
     */
    public suspend fun cancelWaitersForAgent(agentId: AgentId, target: AwaitTarget? = null)
}
