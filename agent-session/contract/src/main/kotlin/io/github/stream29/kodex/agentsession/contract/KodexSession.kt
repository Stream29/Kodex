package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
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

    public val state: AgentState
    public val hasError: Boolean get() = state is AgentState.Completed.Failure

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
) {
    /**
     * Stable address for observing completion (`agent:<id>:completed`).
     */
    public val completionEventId: String
        get() = DynamicEventId.Completed(agentId).encode()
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

    /** Current durable position without opening a runtime. Only a missing Agent returns null. */
    public suspend fun readAgentState(agentId: AgentId): AgentState?

    /** Constructs an uncached runner, or returns null if the Agent has been deleted. */
    public suspend fun newRuntime(agentId: AgentId): AgentRuntime?
}

/** Explicit deletion did not start because a child of the Session is running. */
public class RunningSubagentsPreventDeletion : IllegalStateException("The Session has running subagents.")

/** Explicit archiving was rejected because the Session still has active schedules. */
public class SchedulesPreventArchiving : IllegalStateException("The Session has active schedules.")

/**
 * Returns the strict ancestors of [agentId] from root to direct parent, empty for a root.
 * @throws IllegalStateException if a record is missing or the parent chain is inconsistent.
 */
public suspend fun AgentReadService.getAgentAncestry(agentId: AgentId): List<AgentId> {
    val agent = checkNotNull(getAgentRecord(agentId)) { "Missing agent $agentId." }
    val ancestors = linkedSetOf<AgentId>()
    var parentId = agent.parentAgentId
    while (parentId != null) {
        check(parentId != agentId && ancestors.add(parentId)) { "Cyclic Agent ancestry." }
        val parent = checkNotNull(getAgentRecord(parentId)) { "Missing parent $parentId of agent $agentId." }
        check(parent.rootAgentId == agent.rootAgentId) { "Agent ancestry crossed a Session boundary." }
        parentId = parent.parentAgentId
    }
    check((ancestors.lastOrNull() ?: agentId) == agent.rootAgentId) { "Agent ancestry did not reach its root." }
    return ancestors.toList().asReversed()
}
