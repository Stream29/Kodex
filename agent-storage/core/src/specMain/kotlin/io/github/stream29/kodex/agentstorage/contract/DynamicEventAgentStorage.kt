package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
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

/**
 * Optional extension capability implemented by unified dynamic-event storages (PostgreSQL production
 * and isomorphic in-memory test harnesses) for two-step `spawn_terminal` pre-allocation, atomic
 * batch built-in wait settlement, and authoritative wait inspection/termination.
 */
public interface DynamicEventAgentStorage : MutableKodexAgentStorage {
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

    public suspend fun markManagedWaitTerminatedOrConsumed(
        awaitId: AwaitId,
        terminationReason: String = "WAIT_TERMINATED",
    ): Boolean
}
