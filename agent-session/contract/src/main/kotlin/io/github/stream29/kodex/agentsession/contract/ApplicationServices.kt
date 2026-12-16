package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Reads from durable sources without opening a session, attaching ACP or renewing residency. */
public interface AgentReadService {
    public suspend fun getAgentRecord(agentId: AgentId): StoredAgent?
    public suspend fun getAgentCwd(agentId: AgentId): AgentCwd?
    public suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage?
}

/** Result of a committed child completion transaction. */
public data class ChildCompletionResult(
    public val transitioned: Boolean,
)

public data class AgentCompletionResult(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val completionEpoch: Long = 0L,
    public val completionEventId: String? = null,
)

/** Result of a subagent reopen transaction, projecting the exact transaction's completion event ID. */
public data class AgentReopenResult(
    public val transitioned: Boolean,
    public val completionEpoch: Long = 0L,
    public val completionEventId: String? = null,
)

/** Default upper bound for the TurnStore admission callback executed inside [SessionApplicationService.admitInteractiveControl]. */
public val DefaultInteractiveControlAdmissionTimeout: Duration = 5.seconds

/** Result of a durable root-session archive or unarchive transaction. */
public data class SessionArchiveResult(
    public val lifecycle: SessionLifecycle,
    public val changed: Boolean,
)

/**
 * Result of an explicit interactive turn-control admission (`submit` / `resume`) executed under
 * the durable `agents -> sessions` lock order (Invariant 2).
 */
public data class InteractiveControlAdmissionResult(
    public val admission: ControlAdmission,
    public val reopenedAgent: Boolean = false,
    public val unarchivedSession: Boolean = false,
    public val reopenedCompletionEventId: String? = null,
) {
    init {
        require(!(reopenedAgent && unarchivedSession)) {
            "Subagent reopen and root Session unarchive are mutually exclusive."
        }
    }

    /** True iff this call performed the initial admission of the command ID within the dedup window. */
    public val firstAdmission: Boolean get() = admission == ControlAdmission.Accepted
}

/** Single-reader view of one Agent. Neither the scope nor its storage may escape the callback. */
public interface AgentSnapshotReadScope {
    public val storage: KodexAgentStorage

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

    public suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry
    public suspend fun listEntries(includeArchived: Boolean = true): List<KodexSessionEntry>
    public suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId
    public suspend fun delete(rootAgentId: AgentId)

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
     * Executes an explicit interactive turn-control admission (`submit` / `resume`) while holding
     * the durable lock on [agentId] (and its root `sessions` row when [agentId] is a root).
     *
     * The [admit] callback must invoke only a bounded TurnStore admission bounded by [admitTimeout]
     * without borrowing a nested database connection. Only when [admit] returns
     * [ControlAdmission.Accepted] (first admission, never [ControlAdmission.AlreadyAccepted] or
     * [ControlAdmission.PayloadConflict]) does this transaction perform the entity-scoped reversal:
     * clearing `sessions.archived_at` when [agentId] is a root Session, or clearing
     * `agents.completion_status` when [agentId] is a subagent.
     *
     * Returns `null` if [agentId] does not exist when the lock is acquired.
     */
    public suspend fun admitInteractiveControl(
        agentId: AgentId,
        admitTimeout: Duration = DefaultInteractiveControlAdmissionTimeout,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult?

    /** Returns the persisted root title, or `null` if it is absent or blank. */
    public suspend fun getSessionName(rootAgentId: AgentId): String?

    /** Sets the title of an existing root Session and publishes a catalog change. */
    public suspend fun renameSession(rootAgentId: AgentId, name: String)

    /** Names a root only if still unnamed, returning `false` when absent or already named. */
    public suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean

    /** Persists the child identity, parent anchor and initial wakeup obligation before returning. */
    public suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent

    /**
     * Marks a subagent completed with [outcome] and, on `Open -> Success/Failure` transition,
     * records its direct-parent notification obligation without runtime or AskUser cleanup.
     * Rejects root Sessions (`parentAgentId == null`).
     */
    public suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult

    /**
     * Clears the completion marker on a completed subagent (`Success/Failure -> Open`) and reports
     * whether it changed. Rejects root Sessions (`parentAgentId == null`).
     */
    public suspend fun reopenAgent(agentId: AgentId): Boolean

    /**
     * Same as [reopenAgent], returning the exact transaction's post-reopen `completionEpoch` and
     * `completionEventId` without a racy follow-up read.
     */
    public suspend fun reopenAgentWithResult(agentId: AgentId): AgentReopenResult {
        val transitioned = reopenAgent(agentId)
        val record = getAgentRecord(agentId)
        return AgentReopenResult(
            transitioned = transitioned,
            completionEpoch = record?.completionEpoch ?: 0L,
            completionEventId = record?.completionEventId,
        )
    }

    public suspend fun completeAgent(agentId: AgentId): StoredAgent {
        completeAgent(agentId, AgentCompletionOutcome.Success, null)
        return checkNotNull(getAgentRecord(agentId))
    }

    /**
     * Marks a subagent completed as [AgentCompletionOutcome.Success] and notifies its direct parent
     * only on transition. Missing Agents and roots are no-ops.
     */
    public suspend fun markChildCompleted(agentId: AgentId): ChildCompletionResult {
        if (getAgentRecord(agentId)?.parentAgentId == null) return ChildCompletionResult(false)
        val result = completeAgent(agentId, AgentCompletionOutcome.Success, null)
        return ChildCompletionResult(result.transitioned)
    }

    /** Clears the completion marker only on a completed child and reports whether it changed. */
    public suspend fun reopenChildIfCompleted(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.parentAgentId != null && reopenAgent(agentId)

    /**
     * Copies the exact source as an independent root. A null boundary uses the current head,
     * otherwise [untilExclusive] excludes that index. A running or stale source is rejected
     * without creating an Agent. Continuation and live wait identities are not inherited.
     */
    public suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Int?,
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
    public suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult
}

/** Parallel A-track operations. No active Turn or resident session is required. */
public interface AskUserApplicationService {
    public suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry

    /** Atomically writes the answer, event and (only for SteerTurn) the wakeup obligation. */
    public suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry
}
