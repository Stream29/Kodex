package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlin.time.Instant

public data class BoundPendingSpawnTerminal(
    public val updatedPending: PendingSpawnTerminal,
    public val terminalId: EnvironmentTerminalRef,
    public val dispatchTicket: String,
    public val commitIndex: Long?,
)

public data class TerminalAwaitTransition(
    public val commitIndex: Long,
    public val pendingAwait: PendingSpawnTerminalAwait,
    public val immediateOutcome: EventOutcome?,
)

public data class BuiltinAwaitBatchSettlementResult(
    public val commitIndex: Long,
    /** Keyed by the pending call ID. */
    public val resolvedOutcomes: Map<String, EventOutcome>,
    public val absorbedTerminalRefs: Set<EnvironmentTerminalRef>,
)

public interface DynamicEventAgentStorage : MutableKodexAgentStorage {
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
}
