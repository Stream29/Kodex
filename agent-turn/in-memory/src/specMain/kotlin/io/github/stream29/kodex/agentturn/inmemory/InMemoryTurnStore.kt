@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import kotlinx.coroutines.flow.Flow
import kotlin.time.Clock

/**
 * Process-local in-memory [TurnStore] implementing exact parity with the Redis Lua atomic semantics.
 */
public expect class InMemoryTurnStore(
    leaseTtlMs: Long = 5_000L,
    claimTtlMs: Long = 10_000L,
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    replyTtlMs: Long = 120_000L,
) : TurnStore {
    override suspend fun startTurn(agentId: AgentId, turnId: String, initialState: TurnState): TurnLease
    override suspend fun heartbeatTurn(agentId: AgentId, turnId: String): TurnLease
    override suspend fun getTurnState(agentId: AgentId): TurnState
    override suspend fun checkTurn(agentId: AgentId, turnId: String): TurnState
    override suspend fun listActiveAgentIds(): Set<AgentId>
    override suspend fun transitionTurnState(agentId: AgentId, turnId: String, expectedKind: String?, nextState: TurnState)
    override suspend fun openStreaming(
        agentId: AgentId,
        turnId: String,
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String

    override suspend fun appendStreamChunk(agentId: AgentId, turnId: String, flowId: String, chunk: String)
    override fun subscribeTurnState(agentId: AgentId): Flow<TurnState>
    override fun subscribeStreamChunks(agentId: AgentId, flowId: String): Flow<String>
    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        interruptMode: TurnControlInterruptMode,
    ): String

    override suspend fun enqueueControlIfIdle(agentId: AgentId, control: TurnControl): Boolean
    override suspend fun signalCancel(agentId: AgentId): Boolean
    override suspend fun finishTurn(agentId: AgentId, turnId: String, force: Boolean)
    override suspend fun peekControl(agentId: AgentId): TurnControlEnvelope?
    override suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope>
    override fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>>
    override suspend fun ackControlHead(agentId: AgentId, expectedRaw: String): Boolean
    override suspend fun removeControlMatching(agentId: AgentId, targetRaw: String): Boolean
    override suspend fun removeControlsBatch(agentId: AgentId, targetsRaw: List<String>): Int
    override suspend fun pruneControls(agentId: AgentId, maxEpoch: Long): List<TurnControlEnvelope>
    override suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope>
    override suspend fun hasPendingControls(agentId: AgentId): Boolean
    override suspend fun publishCommandReply(commandId: String, reply: TurnControlReply)
    override suspend fun awaitCommandReply(commandId: String, timeoutMs: Long): TurnControlReply?
    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry>
    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean
    override fun close()
}
