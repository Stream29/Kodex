package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlin.time.Instant

/** Result of durable Step-1 pre-allocation binding `(terminalId, dispatchTicket)` onto a `PendingSpawnTerminal`. */
public data class BoundPendingSpawnTerminal(
    public val updatedPending: PendingSpawnTerminal,
    public val terminalId: EnvironmentTerminalRef,
    public val dispatchTicket: String,
    public val commitIndex: Int?,
)

/** Result of atomically transitioning `PendingSpawnTerminal -> PendingSpawnTerminalAwait` with `event_awaits` registration. */
public data class TerminalAwaitTransition(
    public val commitIndex: Int,
    public val awaitId: AwaitId,
    public val pendingAwait: PendingSpawnTerminalAwait,
    public val immediateOutcome: EventOutcome?,
)

/** Result of atomically settling a batch of built-in waits inside the agent's write lock. */
public data class BuiltinAwaitBatchSettlementResult(
    public val commitIndex: Int,
    public val resolvedOutcomes: Map<AwaitId, EventOutcome>,
    public val consumedAwaitIds: Set<AwaitId>,
    public val absorbedTerminalRefs: Set<EnvironmentTerminalRef>,
)

/** Read-only authoritative projection of a single managed `event_awaits` row. */
public data class ManagedWaitSnapshot(
    public val awaitId: AwaitId,
    public val agentId: AgentId?,
    public val epoch: RevertClock?,
    public val callId: String?,
    public val outcome: EventOutcome?,
    public val consumed: Boolean,
)

public data class AcpWaitScopeKey(
    public val leaseId: String,
    public val turnClock: TurnClock,
    public val promptSeq: Long,
    public val invocationId: String,
    public val attachmentGeneration: Long,
    public val epoch: RevertClock,
)

public data class UnconsumedAcpWaitRecord(
    public val awaitId: AwaitId,
    public val scope: AcpWaitScopeKey,
    public val outcome: EventOutcome?,
)

/**
 * When [alreadyConsumedOrTerminated] is true, the wait was missing or already consumed and nothing was appended.
 * Otherwise this call consumed the wait atomically: [commitIndex] identifies the missing Owner event
 * appended by this call, or is null when consumption succeeded without a new main-track event.
 */
public data class SealedAcpWaitConsumptionResult(
    public val alreadyConsumedOrTerminated: Boolean,
    public val commitIndex: Int?,
)

/**
 * Optional extension capability implemented by unified dynamic-event storages (PostgreSQL production
 * and isomorphic in-memory test harnesses) for two-step `spawn_terminal` pre-allocation, atomic
 * batch built-in wait settlement, and authoritative wait inspection/termination.
 */
public interface DynamicEventAgentStorage : MutableKodexAgentStorage {
    /** True only for a currently pending Ask from a direct child on the event's generation. */
    public suspend fun isPendingSubagentAsk(event: StableSubagentAskEvent): Boolean

    public suspend fun bindPendingSpawnTerminalIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
        environmentId: String,
        prepareDeadline: Instant,
        timestamp: Instant,
    ): BoundPendingSpawnTerminal

    public suspend fun replacePendingWithTerminalAwaitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        oldPending: PendingSpawnTerminal,
        startedAt: Instant,
        timeoutSeconds: Long,
        timestamp: Instant,
    ): TerminalAwaitTransition

    public suspend fun settleBuiltinAwaitsBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit> = emptyList(),
        trailingSourceEventIds: Map<Int, String> = emptyMap(),
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool,
        timestamp: Instant,
    ): BuiltinAwaitBatchSettlementResult

    public suspend fun inspectManagedWait(awaitId: AwaitId): ManagedWaitSnapshot?

    public suspend fun inspectManagedWaits(awaitIds: Collection<AwaitId>): Map<AwaitId, ManagedWaitSnapshot>

    /**
     * Atomically consume the sealed wait and append only a missing inbound event owned by this agent.
     * Timeouts, retirement, delivery failures, non-owner observations and previously committed Owner
     * events return `(false, null)`. A new Owner event returns `(false, index)`; replaying a consumed
     * or missing wait returns `(true, null)` without writing again.
     */
    public suspend fun consumeSealedAcpWaitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        awaitId: AwaitId,
        outcome: EventOutcome,
        timestamp: Instant,
    ): SealedAcpWaitConsumptionResult

    public suspend fun listUnconsumedAcpWaits(): List<UnconsumedAcpWaitRecord>

    /** Recheck scope ownership under lock and close only arbitration-confirmed losers. */
    public suspend fun closeArbitratedAcpWaits(
        closableWaits: Collection<Pair<AcpWaitScopeKey, AwaitId>>,
        terminationReason: String,
        timestamp: Instant,
    ): Set<AwaitId>

    public suspend fun markManagedWaitTerminatedOrConsumed(
        awaitId: AwaitId,
        terminationReason: String = "WAIT_TERMINATED",
    ): Boolean
}
