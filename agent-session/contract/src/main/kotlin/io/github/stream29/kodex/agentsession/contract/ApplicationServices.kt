package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.eventbus.contract.AgentControlTargetPort
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** With no filters, lists unarchived roots. A parent selects direct children only. */
public data class AgentCatalogQuery(
    public val parentAgentId: AgentId? = null,
    public val sessionTypes: Set<String>? = null,
    public val offset: Int = 0,
    public val limit: Int = 20,
) {
    init {
        require(offset >= 0)
        require(limit in 1..200)
    }
}

public data class AgentCatalogPage(public val items: List<AgentCatalogItem>, public val hasMore: Boolean)

public data class AgentCatalogItem(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val sessionType: String,
    public val name: String?,
    public val state: AgentState,
    public val running: Boolean,
    public val cwd: AgentCwd,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
)

public data class SessionCatalogSummary(
    public val rootAgentId: AgentId,
    public val name: String?,
    public val lifecycle: SessionLifecycle,
    public val hasError: Boolean,
    public val running: Boolean,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
) {
    init {
        require(name == null || name.isNotBlank()) {
            "A Session catalog summary name must be null or non-blank."
        }
    }
}

/** Reads from durable sources without opening a session, attaching ACP or renewing residency. */
public interface AgentReadService : AgentControlTargetPort {
    override suspend fun exists(agentId: AgentId): Boolean = getAgentRecord(agentId) != null
    override suspend fun currentRevertClock(agentId: AgentId): RevertClock? = getAgentStorage(agentId)?.currentHead()?.revertClock

    public suspend fun getAgentRecord(agentId: AgentId): StoredAgent?
    public suspend fun getAgentCwd(agentId: AgentId): AgentCwd?
    public suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage?
}

/** Shared budget for waiting for a child's first input and invoking the admission callback. */
public val DefaultInteractiveControlAdmissionTimeout: Duration = 5.seconds

/** The first-input wait exhausted the budget without invoking the follow-up callback. */
public class InitialInputWaitTimeout : Exception("Timed out waiting for initial input admission.")

/** Result of a durable root-session archive or unarchive transaction. */
public data class SessionArchiveResult(
    public val lifecycle: SessionLifecycle,
    public val changed: Boolean,
)

/** Queue admission and any resulting root Session unarchive. */
public data class InteractiveControlAdmissionResult(
    public val admission: ControlAdmission,
    public val unarchivedSession: Boolean = false,
) {
    /** True iff this call performed the initial admission of the command ID within the dedup window. */
    public val firstAdmission: Boolean get() = admission == ControlAdmission.Accepted
}

public data class BackendAskReceipt(
    public val agentId: AgentId,
    public val entry: AskUserEntry,
    public val revertClock: RevertClock,
)

/** Single-reader view of one Agent. Neither the scope nor its storage may escape the callback. */
public interface AgentSnapshotReadScope {
    public val storage: KodexAgentStorage

    /**
     * Reads [agentId]'s persisted neighbors in the same snapshot as [storage].
     * With [includeChildren], returns direct children and the selected working directory,
     * even when there are no children. Otherwise reads the selected Agent and its immediate
     * parent for the open snapshot, retaining the selected root's lifecycle.
     *
     * [AgentNeighborhood.selected]'s [StoredAgentSummary.hasPendingAsk] must be evaluated at
     * [storage]'s `currentHead()` cut and left unredacted for both root Agents and subagents.
     */
    public suspend fun readNeighborhood(
        agentId: AgentId,
        includeChildren: Boolean,
        activeAgentIds: Set<AgentId>,
    ): AgentNeighborhood?
}

/** Entity operations return durable results, not Turn queue admission. */
public interface SessionApplicationService : AgentReadService {
    /** Returns null for an absent Agent. Run reads serially; fetch external runtime facts before entering. */
    public suspend fun <T> withAgentReadSnapshot(
        agentId: AgentId,
        block: suspend AgentSnapshotReadScope.() -> T,
    ): T?

    /**
     * Reads pending AskUser entries of [parentAgentId]'s direct children in one read snapshot,
     * ordered by each child's latest commit activity descending (then child ID descending)
     * and snapshot entry order. Returns `null` when [parentAgentId] does not exist.
     */
    public suspend fun readPendingChildAsks(parentAgentId: AgentId): List<BackendAskReceipt>?

    public suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry
    public suspend fun listEntries(includeArchived: Boolean = true): List<KodexSessionEntry>
    public suspend fun listSessionSummaries(includeArchived: Boolean = true): List<SessionCatalogSummary>
    public suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage
    public suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig, name: String? = null): AgentId

    /**
     * Returns `false` if the target is absent under the tree lock, or `true` after the tree
     * deletion commits and post-commit processing returns. External cleanup is best effort.
     * A failure does not imply that deletion did not commit.
     *
     * @throws SessionNotFound if the target exists but is not a root.
     * @throws RunningSubagentsPreventDeletion if a descendant has an active lease.
     */
    public suspend fun delete(rootAgentId: AgentId): Boolean

    /**
     * Idempotently archives a root Session (`Active -> Archived`).
     *
     * Acquires locks in `agents -> sessions` order and rejects scheduled sessions with
     * [SchedulesPreventArchiving]. Returns `null` when [rootAgentId] does not address a root Session.
     */
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult?

    /**
     * Idempotently unarchives a root Session (`Archived -> Active`; `Active` and `Scheduled` are no-ops).
     *
     * Acquires locks in `agents -> sessions` order and clears `sessions.archived_at`.
     * Returns `null` when [rootAgentId] does not address a root Session.
     */
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult?

    /**
     * Returns `null` for a missing Agent. A child Steer waits while the initial input can still
     * enter the current epoch's queue for the first time, not for its execution. This wait and
     * [admit] share [admitTimeout]; blocking JDBC may overrun it. [InitialInputWaitTimeout]
     * means the budget expired before calling [admit], not an unknown queue outcome.
     *
     * For a child, [admit] runs without database locks or a transaction. For a root, it runs
     * under the tree and root row locks and must not borrow another database connection.
     * Only a first admission ([ControlAdmission.Accepted]) with a matching or unspecified
     * target epoch can unarchive the root (`Root.Archived -> Root.Active`).
     */
    public suspend fun admitInteractiveControl(
        agentId: AgentId,
        control: TurnControl,
        admitTimeout: Duration = DefaultInteractiveControlAdmissionTimeout,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult?

    /** Returns the persisted root title, or `null` if it is absent or blank. */
    public suspend fun getSessionName(rootAgentId: AgentId): String?

    /** Reads `revert_clock` for an existing unnamed root Session, or `null` when absent, non-root, or named. */
    public suspend fun readUnnamedRootRevertClock(rootAgentId: AgentId): RevertClock?

    /**
     * Checks in one read snapshot that [rootAgentId] is still an unnamed root at [expectedRevertClock]
     * with no persisted non-blank user `InputText` in history.
     */
    public suspend fun isUnnamedRootEligibleForAutoTitle(
        rootAgentId: AgentId,
        expectedRevertClock: RevertClock,
    ): Boolean

    public suspend fun getAgentName(agentId: AgentId): String? = getSessionName(agentId)

    /** Immediately renames a root or child without appending history or changing execution clocks. */
    public suspend fun renameAgent(agentId: AgentId, name: String)

    /** Sets the title of an existing root Session and publishes a catalog change. */
    public suspend fun renameSession(rootAgentId: AgentId, name: String)

    /**
     * Names a root only if still unnamed at [expectedRevertClock], returning `false` when absent,
     * non-root, already named, or at a different revert epoch.
     */
    public suspend fun compareAndSetDefaultSessionName(
        rootAgentId: AgentId,
        name: String,
        expectedRevertClock: RevertClock,
    ): Boolean

    /**
     * Persists the child identity, parent anchor and initial wakeup obligation before returning.
     * Delivery is asynchronous; [admitInteractiveControl] orders later input behind the initial one.
     *
     * @return the created child, or `null` only when the parent source is missing under the tree
     * lock and this call inserted nothing.
     */
    public suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent?

    /**
     * Copies the exact source as an independent root. A null boundary uses the current head,
     * otherwise [untilExclusive] excludes that index. A running or stale source is rejected
     * without creating an Agent. Continuation and live wait identities are not inherited.
     */
    public suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Long?,
        expectedRevertClock: RevertClock? = null,
    ): AgentForkCopy?
}

/** Validates the caller and Agent, then admits controls without opening a session. */
public interface TurnApplicationService {
    public suspend fun enqueue(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
    ): ControlAdmission

    /** Cancellation bypasses the queue and preserves commands that have not been claimed. */
    public suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?, reason: TurnStopReason): StopResult
}

/** Parallel A-track operations. No active Turn or resident session is required. */
public interface AskUserApplicationService {
    /** Rejects invalid forms without creating a question or notifying its recipient. */
    public suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry

    /**
     * Atomically writes the answer, event and (only for SteerTurn) the wakeup obligation.
     * An invalid answer is rejected without settling the question or unarchiving the session.
     */
    public suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry
}
