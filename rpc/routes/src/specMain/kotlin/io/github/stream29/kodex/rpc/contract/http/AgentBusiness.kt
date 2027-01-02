package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentCommitsQuery
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.CommitProgressRequest
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.CreateAskUserRequest
import io.github.stream29.kodex.rpc.models.ListAskUsersQuery
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.ThrowTurnRequest
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.Flow

/**
 * Observation does not extend agent residency. Cancelling a wait does not roll back
 * work accepted by the agent owner; stop targets the observed lease.
 */
public interface AgentBusiness {
    public suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult
    public suspend fun history(agentId: AgentId, query: AgentHistoryQuery): AgentHistoryResult

    /**
     * Personal on-demand read of currently authorized workspace context sources (A73), independent
     * of A68 static history. Requires `X-Kodex-Expected-Subject` and live operator, personal+history,
     * and per-environment file-read authorization on every scan and item read; client adapters must
     * disable automatic transport retries (`mayRetry = { false }`), and results must never be
     * persisted to client SQLite.
     */
    public suspend fun contextSources(agentId: AgentId, query: ContextSourcesQuery): ContextSourcesResult =
        throw UnsupportedOperationException("Context sources are not available.")

    public suspend fun renameAgent(agentId: AgentId, name: String)

    /** Root-only rename over `A43` (`requireRoot = true`), rejecting non-root targets without mutating. */
    public suspend fun renameSession(rootAgentId: AgentId, name: String)

    /** Filtered, paginated timeline commit read (`A76`) returning grouped commit parts without JVM storage objects. */
    public suspend fun readCommits(agentId: AgentId, query: AgentCommitsQuery): AgentCommitsPage

    /** Durable/live status and configuration projection (`A77`); compaction status stays on `A71` (`compactResult`). */
    public suspend fun statusSnapshot(query: AgentStatusSnapshotQuery = AgentStatusSnapshotQuery()): AgentStatusSnapshotProjection

    /**
     * Personal-only A52 atomic detail stream (`GET /api/agents/{agentId}/controls/changes`, §4.4).
     *
     * Upgrades legacy `ControlsSnapshot` to [AgentDetailFrame]: the first four fields (`controls`,
     * `queueVersion`, `internalActiveOrReserved`, `retainedOrClaimed`) come from one indivisible
     * store read, paired with an independent explicit three-state `acpOptionsRevision`
     * (`Available(bridgeId, configRev)` / `Unbound` / `Unavailable`). Rejects zero-frame EOF and
     * regressed `queueVersion` within an observation round.
     */
    public fun observeControlsSnapshot(agentId: AgentId): Flow<AgentDetailFrame>

    /**
     * Target-scoped A72 observation stream (`GET /api/agents/{agentId}/state/changes`, `AgentState`/S →
     * `AgentAction.Observe`). Opens strictly with a target-matched [AgentStateFrame.Snapshot] before
     * emitting incremental target `D`/`L` updates, proven target deletion, or (when independent
     * `AgentAction.ListAgents` is authorized) `ChildrenChanged(parentAgentId)`. Never carries owner `H`
     * or personal `ActiveSet`.
     */
    public fun observeAgentState(agentId: AgentId): Flow<AgentStateFrame>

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

    /**
     * Admits a turn control command (HTTP 202). The returned [TurnControlAccepted] proves only
     * that the exact requested `commandId` was admitted, not that its effect has occurred;
     * implementations must fail with `BusinessCallFailure.Unconfirmed` on the same route if the
     * receipt's `commandId` does not match the request. Applies to [submit], [resume], [compact],
     * [switchLlm], and [revertTo].
     */
    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted
    public suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, request: BusinessRequests.SubmitAnswer,
    ): AskUserEntry
    /** See [submit] for the HTTP 202 matching-`commandId` admission guarantee and `Unconfirmed` failure semantics. */
    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtRevertClock): TurnControlAccepted
    /** See [submit] for the HTTP 202 matching-`commandId` admission guarantee and `Unconfirmed` failure semantics. */
    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact): TurnControlAccepted
    /**
     * Read-only lookup for a manual [compact] outcome bound to `(agentId, request.commandId, request.targetRevertClock)`.
     * Never dispatches or retries control commands. Implementations must fail with `BusinessCallFailure.Unconfirmed`
     * on the same route if the response `commandId` differs, or if both requested and returned `targetRevertClock`
     * are non-null and differ.
     */
    public suspend fun compactResult(agentId: AgentId, request: CompactResultQuery): CompactResult
    /** See [submit] for the HTTP 202 matching-`commandId` admission guarantee and `Unconfirmed` failure semantics. */
    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted
    /**
     * Target-addressed reconfiguration over `A61` accepting either a numeric Agent ID or literal `"self"`.
     * See [submit] for the HTTP 202 matching-`commandId` admission guarantee and pre-evaluation nonce requirement.
     */
    public suspend fun switchLlmTarget(target: AgentTargetToken, request: TurnControlRequests.SwitchLlm): TurnControlAccepted
    /** See [submit] for the HTTP 202 matching-`commandId` admission guarantee and `Unconfirmed` failure semantics. */
    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted

    /** Bypasses the queue, targets only the observed live lease or parked AwaitPending, and never clears queued commands. */
    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult

    /** Records an agent progress note (`A74`, HTTP 202, pre-evaluation nonce required). Agents may target only themselves. */
    public suspend fun commitProgress(request: CommitProgressRequest): TurnControlAccepted

    /** Fails the caller's own active invocation turn (`A75`); fixes lease before reading any remote file and never chases the next turn. */
    public suspend fun throwTurn(request: ThrowTurnRequest): StopResult

    /** Creates an asynchronous `SteerTurn` AskUser entry (`A78`) returning agent, entry, and revert clock. */
    public suspend fun createAskUser(request: CreateAskUserRequest): AskUserReceipt

    /** Synchronous create-and-wait (`A79`) over `POST + Snapshot + NeverReplay`; withdraws only this creator's ask on disconnect before answer. */
    public suspend fun createAskAndWait(request: CreateAskUserRequest): RequestUserInputResponse

    /** Reads one AskUser entry at the current revert clock (`A80`). */
    public suspend fun readAskUser(agentId: AgentId, askId: AskId): AskUserReceipt?

    /** Lists AskUser entries for an explicit target or pending direct-child asks when omitted (`A81`). */
    public suspend fun listAskUsers(query: ListAskUsersQuery = ListAskUsersQuery()): List<AskUserReceipt>

    /** Read-only `FiniteStream` wait for one AskUser answer (`A82`); binds initial revert clock without withdrawing. */
    public fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): Flow<RequestUserInputResponse>
}

/** Session lifecycle operations remain independent of the session kernel. */
public interface StatelessSessionBusiness {
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun forkAgent(agentId: AgentId): AgentId
    public suspend fun forkAgentHistory(agentId: AgentId, boundary: BusinessRequests.HistoryBoundary): AgentId
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
}
