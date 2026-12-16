package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Instant

/** Persisted metadata and commands for one root Session entry. */
public interface KodexSessionEntry {
    /** The persisted root Agent ID identifying this Session. */
    public val rootAgentId: AgentId

    /** The persisted root Session title, or `null` while unnamed. */
    public val name: String?

    /** Exact timestamp zero for this entry, or `null` when timestamp zero is absent. */
    public val createdAt: Instant?

    /** Latest recorded entry activity, or `null` when no timestamp has been persisted. */
    public val lastActivityAt: Instant?

    /** Mutually exclusive root Session container lifecycle (`Active | Scheduled | Archived`). */
    public val lifecycle: SessionLifecycle

    /** Whether the root Agent's current durable execution frontier is `Error`. */
    public val hasError: Boolean

    /** Whether the root held a Turn lease when this entry was read. */
    public val running: Boolean

    public val cwd: AgentCwd
    public val providerConfig: AgentProviderConfig

    /** Creates the idempotent archive marker for this root Session. */
    public suspend fun archive()

    /** Removes the idempotent archive marker for this root Session. */
    public suspend fun unarchive()
}

/** Persisted identity and direct parent relation, independent of runtime residency. */
public data class StoredAgent(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val completionStatus: AgentCompletionOutcome?,
    public val completionEpoch: Long = 0L,
) {
    init {
        require(parentAgentId != null || completionStatus == null) {
            "Root Agent $agentId cannot carry completionStatus."
        }
        require(completionEpoch >= 0L) {
            "Agent $agentId completionEpoch must be non-negative: $completionEpoch"
        }
    }

    public val completed: Boolean get() = completionStatus != null

    /**
     * Current generation's completion event ID (`agent:<id>:completed:<epoch>`) for subagents;
     * always `null` for root Sessions (roots never emit `Completed`).
     */
    public val completionEventId: String?
        get() = if (parentAgentId != null) DynamicEventId.Completed(agentId, completionEpoch).encode() else null

    public constructor(agentId: AgentId, rootAgentId: AgentId, parentAgentId: AgentId?, completed: Boolean) :
        this(agentId, rootAgentId, parentAgentId, AgentCompletionOutcome.Success.takeIf { completed }, 0L)
}

/** An unopened, independent Session and its source settings at the captured fork boundary. */
public data class AgentForkCopy(
    public val rootAgentId: AgentId,
    public val boundarySettings: KodexAgentSettings,
)

/** Rejections before copying into a new Agent; decided by the original fork transaction. */
public sealed class AgentForkRejected(message: String) : IllegalArgumentException(message) {
    public class Running : AgentForkRejected("Cannot fork a running Agent.")
    public class Uninitialized : AgentForkRejected("Cannot fork an uninitialized Agent.")
    public class Boundary : AgentForkRejected("Invalid fork boundary.")
}

/** Durable Session access; runtime ownership starts when a runner acquires its Turn lease. */
public interface KodexSessionRepository : CoroutineScope, SessionApplicationService {
    /** Authoritative [TurnStore] shared by sessions managed by this repository. */
    public val turnStore: TurnStore

    /** Constructs an uncached runner, or returns null if the Agent has been deleted. */
    public suspend fun newRuntime(agentId: AgentId): AgentRuntime?
}

/** Explicit deletion did not start because a child of the Session is running. */
public class RunningSubagentsPreventDeletion : IllegalStateException("The Session has running subagents.")

/** Explicit archiving was rejected because the Session still has active schedules. */
public class SchedulesPreventArchiving : IllegalStateException("The Session has active schedules.")

/** Resolves the stored Agent's immutable lineage in root-to-self order. */
public suspend fun AgentReadService.getAgentAncestry(agent: StoredAgent): List<AgentId> {
    val childToRoot = mutableListOf(agent.agentId)
    val visited = mutableSetOf(agent.agentId)
    var parentId = agent.parentAgentId
    while (parentId != null) {
        check(visited.add(parentId)) { "Cyclic Agent ancestry." }
        val parent = checkNotNull(getAgentRecord(parentId))
        check(parent.rootAgentId == agent.rootAgentId) { "Agent ancestry crossed a Session boundary." }
        childToRoot += parentId
        parentId = parent.parentAgentId
    }
    return childToRoot.asReversed()
}
