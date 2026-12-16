package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.flow.Flow

/**
 * Observation does not extend agent residency. Cancelling a wait does not roll back
 * work accepted by the agent owner; stop targets the observed lease.
 */
public interface AgentBusiness {
    public suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult
    public suspend fun history(agentId: AgentId, query: AgentHistoryQuery): AgentHistoryResult

    public suspend fun countCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All,
    ): Int
    public suspend fun getFirstCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All, limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>
    public suspend fun getLastCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All, limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>
    public suspend fun summarizeWorkIntervals(
        agentId: AgentId, cacheNonce: Long, ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary>
    public suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean
    public suspend fun renameSession(agentId: AgentId, name: String)
    public suspend fun getStateAt(position: AgentStatePosition): AgentStateSnapshot

    /** The first three streams send a current snapshot before live changes. */
    public fun observeHead(agentId: AgentId): Flow<TimelineHead>
    public fun observeTurnState(agentId: AgentId): Flow<TurnState>
    public fun observeControlsSnapshot(agentId: AgentId): Flow<ControlsSnapshot>

    /**
     * One subscription attempt for a single flow. On a gap or transport loss, resume from
     * the next unapplied offset, not from the snapshot watermark. If the flow has retired
     * or data is no longer retained, reread TurnState and Head and reconcile with history.
     * Replace transient parts only with the corresponding persisted history, not merely
     * because an unrelated AskUser/observation write advanced Head or this stream hit EOF.
     * A generation change discards old-generation content; a replacement flow has a
     * different identity even at the same history position.
     */
    public fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame>

    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted
    public suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, request: BusinessRequests.SubmitAnswer,
    ): AskUserEntry
    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted
    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted
    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted
    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted
    public suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted

    /** Bypasses the queue, signals only the observed lease and never clears queued commands. */
    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult

    /** Subagent-only completion; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun completeAgent(agentId: AgentId, request: BusinessRequests.CompleteAgent): AgentCompletionReceipt
    /** Subagent-only reopen; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun reopenAgent(agentId: AgentId): AgentReopenReceipt

    /** Independent A41 configuration snapshots; not part of the session-kernel streams. */
    public fun observeAcpConfigOptions(agentId: AgentId): Flow<List<AcpConfigOption>>
}

/** Session lifecycle and catalog operations remain independent of the session kernel. */
public interface StatelessSessionBusiness {
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun forkAgent(agentId: AgentId): AgentId
    public suspend fun forkAgentHistory(agentId: AgentId, boundary: BusinessRequests.HistoryBoundary): AgentId
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt

    /** Existing G87 invalidation signal for group, page, task, and subagent catalog queries. */
    public fun observeSessionCatalog(): Flow<Long>
}
