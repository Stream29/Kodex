package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.flow.Flow

/**
 * v0.15 session-kernel queries, subscriptions and mutations. None of these operations
 * requires opening or retaining a resident session. Unchanged agent queries and entity
 * operations keep their existing route descriptors.
 */
public interface StatelessAgentBusiness {
    public suspend fun getHead(agentId: AgentId): TimelineHead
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

    /** New errors only; reconnecting does not replay missed failures. */
    public fun observeTurnErrors(agentId: AgentId): Flow<TurnError>

    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted
    public suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer,
    ): TurnControlAccepted
    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted
    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted
    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted
    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted
    public suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted

    /** Bypasses the queue, signals only the observed lease and never clears queued commands. */
    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult

    public suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult
    /** Subagent-only completion; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun completeAgent(agentId: AgentId, request: BusinessRequests.CompleteAgent): AgentCompletionReceipt
    /** Subagent-only reopen; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun reopenAgent(agentId: AgentId): AgentReopenReceipt
    public suspend fun createAskUser(agentId: AgentId, request: BusinessRequests.CreateAsk): AskUserEntry

    /** Independent A41 configuration snapshots; not part of the five session-kernel streams. */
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
