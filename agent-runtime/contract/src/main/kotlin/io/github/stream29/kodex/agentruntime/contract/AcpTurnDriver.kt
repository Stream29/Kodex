package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import kotlinx.coroutines.flow.StateFlow

/**
 * Signals that a turn failed due to a recoverable infrastructure interruption (for example, a
 * remote ACP environment going offline or a mid-turn bridge disconnect) and should be handed back
 * to `TurnWatchdog` via `TurnStore.releaseTurnForRecovery` rather than sealed as terminal.
 */
public open class RecoverableTurnInterruptionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Polymorphic turn driver for [io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings.Acp]
 * sessions, scoped 1:1 to a single resident [AgentRuntime].
 *
 * Dispatched dynamically from `settings.runner` at each turn or compaction boundary so a session
 * can switch between `Responses` and `Acp` without changing `AgentId` or runtime identity.
 */
public interface AcpTurnDriver : AutoCloseable {
    /** Latest visible ACP session config options (`mode` hidden for `agy` clients). */
    public val liveConfigOptions: StateFlow<List<AcpConfigOption>>

    /**
     * Executes one ACP turn against the current `settings.runner as AgentRunnerSettings.Acp`.
     *
     * Consumes pending steer via [KodexAgentState.consumeSteer] (or handles stateful Watchdog
     * recovery when [hadResumeControl] is true and steer is empty), streams deltas via
     * [KodexAgentState.withStreamingTurn], commits durable tool/plan/usage/message records, and
     * may cancel an active `session/prompt` for a queued user message in the current epoch.
     * Background events and structured answers do not interrupt the prompt.
     */
    public suspend fun runTurn(
        state: KodexAgentState,
        leaseControls: StateFlow<List<TurnControlEnvelope>>,
        hadResumeControl: Boolean,
    )

    /**
     * Runs explicit or threshold-triggered ACP compaction, writing a `StableSummaryCompaction`
     * checkpoint, advancing `windowNumber + 1`, clearing `externalSessionId = null`, and releasing
     * the live bridge handle.
     */
    public suspend fun compact(
        state: KodexAgentState,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int

    /** Applies an ACP session config option on the attached bridge and updates `configOverrides`. */
    public suspend fun setConfigOption(
        state: KodexAgentState,
        configId: String,
        value: String,
    ): List<AcpConfigOption>

    /** Generates a handoff summary from the live ACP session (or deterministic fallback) without committing. */
    public suspend fun produceHandoffSummary(
        state: KodexAgentState,
        snapshotIndex: Int,
    ): String

    /** Releases any attached ACP bridge (called on runner/cwd switch, compaction, or shutdown). */
    public suspend fun closeBridge()

    /** Notifies this driver that a remote environment daemon generation disconnected. */
    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long)

    override fun close()
}
