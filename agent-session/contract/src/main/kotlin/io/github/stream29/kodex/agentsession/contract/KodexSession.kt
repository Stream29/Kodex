package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Default idle residency TTL granted or renewed by [KodexSessionRepository.open]. */
public val DefaultKodexSessionTtl: Duration = 60.seconds

/** Default interval for automatic TTL renewal while [AgentRuntime.runningTurn] is non-null. */
public val DefaultKodexSessionRenewalInterval: Duration = 20.seconds

/** [AgentStopEvent] paired with its owning root Session [rootAgentId] and concrete [agentId]. */
public data class IndexedAgentStopEvent(
    public val rootAgentId: AgentId,
    public val event: AgentStopEvent,
    public val agentId: AgentId = rootAgentId,
)

/**
 * One exclusively owned Agent (root or child) in a Kodex session.
 *
 * This interface combines one Agent's observable mutable storage with the
 * runtime created when this session is opened.
 */
public interface KodexAgentSession : CoroutineScope {
    public val rootAgentId: AgentId
    public val storage: MutableObservableKodexAgentStorage

    /** The AgentRuntime owned by this open session. */
    public val runtime: AgentRuntime
}

/** Persisted metadata and commands for one root Session entry. */
public interface KodexSessionEntry {
    /** The persisted root Agent ID identifying this Session. */
    public val rootAgentId: AgentId

    /** The latest root Agent name, or `null` while the entry is uninitialized. */
    public val name: String?

    /** Exact timestamp zero for this entry, or `null` when timestamp zero is absent. */
    public val createdAt: Instant?

    /** Latest recorded entry activity, or `null` when no timestamp has been persisted. */
    public val lastActivityAt: Instant?

    /** Whether this root Session was archived when the snapshot was listed. */
    public val archived: Boolean

    /** Whether this repository had a live owner for the entry when this snapshot was read. */
    public val isActive: Boolean

    /** Root runtime runningTurn presence sampled from that owner, not a live subscription. */
    public val running: Boolean

    /** Bound execution environment identifier for this root Session, or `null` when unspecified. */
    public val environmentId: String?
        get() = null

    /** Wire runner kind (`responses` or `acp`) for this root Session. */
    public val runnerKind: String
        get() = "responses"

    /** Bound ACP client config ID when [runnerKind] is `acp`, otherwise `null`. */
    public val clientConfigId: String?
        get() = null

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
    public val completed: Boolean,
)

/** An unopened, independent Session and its source settings at the captured fork boundary. */
public data class AgentForkCopy(
    public val rootAgentId: AgentId,
    public val boundarySettings: KodexAgentSettings,
)

/** The source's live owner changed before storage capture. */
public class AgentForkSourceChanged : IllegalStateException("The fork source's active owner changed.")

/** The source's durable cache nonce changed before storage capture. */
public class AgentForkCacheNonceMismatch : IllegalStateException("The fork source's cache nonce changed.")

/** Rejections before copying into a new Agent; decided by the original fork transaction. */
public sealed class AgentForkRejected(message: String) : IllegalArgumentException(message) {
    public class Running : AgentForkRejected("Cannot fork a running Agent.")
    public class Uninitialized : AgentForkRejected("Cannot fork an uninitialized Agent.")
    public class Boundary : AgentForkRejected("Invalid fork boundary.")
}

/**
 * One collection of root Session entries owning in-memory [KodexAgentSession] residency and TTL.
 */
public interface KodexSessionRepository : CoroutineScope {
    /** Authoritative [TurnStore] shared by sessions managed by this repository. */
    public val turnStore: TurnStore

    /** Snapshot of current runtime owners keyed by AgentId (root or child). */
    public val openSessions: StateFlow<Map<AgentId, KodexAgentSession>>

    /** The earliest armed timeout for each Agent, including nonresident Sessions. */
    public val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>>

    /** Aggregated [AgentRuntime.stopEvents] from all open Sessions in this repository. */
    public val stopEvents: Flow<IndexedAgentStopEvent>

    /** Reads one exact root Session as an actionable entry without scanning other metadata. */
    public suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry

    /** Persisted identity lookup; never opens or renews an owner. */
    public suspend fun getAgentRecord(agentId: AgentId): StoredAgent?

    /** Opens or renews an exact Agent; returns null if it does not exist. */
    public suspend fun openAgent(agentId: AgentId): KodexAgentSession?

    /** Opens or renews the Agent only if [expected] is still its armed await deadline. */
    public suspend fun openForAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline): KodexAgentSession?

    /**
     * Lists root Session catalog metadata.
     *
     * When `false`, archived entries are filtered out.
     */
    public suspend fun listEntries(includeArchived: Boolean = true): List<KodexSessionEntry>

    /** Creates one uninitialized root Agent, then returns its root [AgentId]. */
    public suspend fun create(): AgentId

    /**
     * Creates one uninitialized root Agent bound to [environmentId] (and optional ACP [clientConfigId]),
     * returning its root [AgentId].
     */
    public suspend fun create(
        environmentId: String?,
        clientConfigId: String? = null,
    ): AgentId = create()

    /**
     * Returns the persisted Session `environment_id` governing [agentId] (for both root and
     * descendant subagent records), or `null` when unknown or unsupported.
     */
    public suspend fun getSessionEnvironmentId(agentId: AgentId): String? = null

    /** Returns whether this root Session has been explicitly renamed by the user. */
    public suspend fun isManuallyRenamed(rootAgentId: AgentId): Boolean = false

    /** Marks this root Session as explicitly renamed so automatic titles will not overwrite its name. */
    public suspend fun markManuallyRenamed(rootAgentId: AgentId): Unit = Unit

    /**
     * Copies the effective history of the exact source Agent to a new root. A null boundary
     * captures the latest window; otherwise the boundary is exclusive. Returns null for a
     * missing Agent. [expectedOwner] is the owner already locked by the caller, or null for a
     * nonresident source. A changed owner rejects the capture rather than rebinding it.
     */
    public suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
        expectedCacheNonce: Long? = null,
    ): AgentForkCopy?

    /** Opens (or reuses) one root Session entry and grants/renews its residency TTL. */
    public suspend fun open(rootAgentId: AgentId): KodexAgentSession

    /** Closes the in-memory [KodexAgentSession] for [rootAgentId] if currently open. */
    public suspend fun closeSession(rootAgentId: AgentId)

    /** Closes all currently open in-memory [KodexAgentSession]s without deleting persisted data. */
    public suspend fun closeAllSessions()

    /** Removes one root Session entry and its complete subtree and storage. */
    public suspend fun delete(rootAgentId: AgentId)
}

/** Explicit deletion did not start because a child of the Session is running. */
public class RunningSubagentsPreventDeletion : IllegalStateException("The Session has running subagents.")

/** Resolves the stored Agent's immutable lineage in root-to-self order. */
public suspend fun KodexSessionRepository.getAgentAncestry(agent: StoredAgent): List<AgentId> {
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
