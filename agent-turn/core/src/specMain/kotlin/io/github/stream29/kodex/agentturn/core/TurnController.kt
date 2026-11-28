package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CoroutineScope

/**
 * Runtime configuration for [TurnController].
 */
public data class TurnControllerConfig(
    public val heartbeatIntervalMs: Long = 1_000L,
    public val externalWorker: Boolean = false,
    public val defaultReplyTimeoutMs: Long = 15_000L,
) {
    init {
        require(heartbeatIntervalMs > 0L) { "heartbeatIntervalMs must be positive, got $heartbeatIntervalMs." }
        require(defaultReplyTimeoutMs > 0L) { "defaultReplyTimeoutMs must be positive, got $defaultReplyTimeoutMs." }
    }
}

/**
 * Pure-read durable snapshot of an Agent's current frontier and pending tool state.
 */
public data class TurnAgentSnapshot(
    public val frontier: StorageFrontier,
    public val hasNonAwaitPending: Boolean,
    public val hasOnlyAwaitPending: Boolean,
    public val isLegallyParked: Boolean,
    public val pendingCalls: List<PendingToolCall>,
)

/**
 * Handle bound to an active Turn lease passed to [TurnAgentDriver] callbacks.
 */
public interface ActiveTurnHandle {
    public val agentId: AgentId
    public val turnId: String
    public val turnStore: TurnStore

    public suspend fun checkTurn(): TurnState

    public suspend fun transitionState(
        expectedKind: String?,
        nextState: TurnState,
    )

    public suspend fun openStreaming(
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String

    public suspend fun appendStreamChunk(
        flowId: String,
        chunk: String,
    )

    public suspend fun isCancellingOrSteered(): Boolean
}

/**
 * Result of executing one LLM step inside an active Turn.
 */
public sealed interface TurnLlmStepOutcome {
    public data object Completed : TurnLlmStepOutcome
    public data class SealedToolBatch(public val batchId: String) : TurnLlmStepOutcome
    public data object Steered : TurnLlmStepOutcome
    public data object Cancelled : TurnLlmStepOutcome
}

/**
 * Result of executing the active Turn's owned pending tool batch.
 */
public sealed interface TurnToolStepOutcome {
    public data object Completed : TurnToolStepOutcome
    public data object Cancelled : TurnToolStepOutcome
}

/**
 * Durable Agent execution callbacks orchestrated by [TurnController].
 */
public interface TurnAgentDriver {
    public val agentId: AgentId
    public val storage: MutableKodexAgentStorage

    public suspend fun inspectState(): TurnAgentSnapshot

    public suspend fun executeLlmStep(turn: ActiveTurnHandle): TurnLlmStepOutcome

    public suspend fun executePendingTools(
        turn: ActiveTurnHandle,
        batchId: String,
    ): TurnToolStepOutcome

    public suspend fun clearPendingTools(
        turn: ActiveTurnHandle,
        reason: String,
    )

    public suspend fun consumeSteerEvents(
        turn: ActiveTurnHandle,
        events: List<AgentCommit.Steerable>,
    )

    public suspend fun executeCompact(turn: ActiveTurnHandle)

    public suspend fun executeUpdateSettings(
        turn: ActiveTurnHandle,
        expected: KodexAgentSettings,
        newSettings: KodexAgentSettings,
    )

    public suspend fun executeAppendUserMessage(
        turn: ActiveTurnHandle,
        commit: StableUserMessage,
    )

    public suspend fun executeCompleteAwait(
        turn: ActiveTurnHandle,
        callId: String,
        reason: String,
    )

    public suspend fun onTurnCancelled(turn: ActiveTurnHandle) {}
}

/**
 * Pure-Redis Turn orchestrator owning the unified FIFO control queue, cooperative cancellation,
 * lease heartbeats, and crash-leftover pending-tool protection.
 */
public interface TurnController {
    public val config: TurnControllerConfig

    public suspend fun submit(events: List<AgentCommit.Steerable>): String

    public suspend fun submitAsync(
        events: List<AgentCommit.Steerable>,
        scope: CoroutineScope,
    ): String

    public suspend fun resume()

    public suspend fun resumeAsync(scope: CoroutineScope)

    public suspend fun compact()

    public suspend fun clearPending()

    public suspend fun revertTo(
        expectedEpoch: Long,
        untilExclusive: Int,
        timeoutMs: Long = config.defaultReplyTimeoutMs,
    ): TurnControlReply

    public suspend fun updateSettings(
        expected: KodexAgentSettings,
        newSettings: KodexAgentSettings,
        timeoutMs: Long = config.defaultReplyTimeoutMs,
    ): TurnControlReply

    public suspend fun appendUserMessage(
        commit: StableUserMessage,
        timeoutMs: Long = config.defaultReplyTimeoutMs,
    ): TurnControlReply

    public suspend fun completeAwait(
        callId: String,
        reason: String,
    )

    /**
     * Signals cooperative cancellation directly on the active Turn, bypassing the control queue.
     *
     * @return `true` if an active non-cancelling Turn transitioned to Cancelling, `false` when idle or already cancelling.
     */
    public suspend fun stop(): Boolean

    /**
     * Acquires the exclusive Turn lease and drives the Turn loop until idle or cancelled.
     *
     * @return `true` if terminated by cancellation (e.g. [stop]), `false` if completed normally or after handling a queued `RevertTo`.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException if another Turn already holds the lease.
     */
    public suspend fun driveTurn(): Boolean
}

/**
 * Creates a [TurnController] backed by [turnStore], optional global wakeup [mq], and [driver].
 */
public expect fun TurnController(
    turnStore: TurnStore,
    mq: MqBroker?,
    driver: TurnAgentDriver,
    config: TurnControllerConfig = TurnControllerConfig(),
): TurnController
