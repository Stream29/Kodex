package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.openai.ToolSpec

/** Shared application resources. Only an acquired turn receives write capabilities. */
public interface LlmProvider {
    public val admission: ExecutionAdmission

    public fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        writes: RequestWrites,
        control: RequestControl,
        remote: RemoteToolWrites,
    ): LlmTurn

    public suspend fun retire(agentId: AgentId)

    public fun isIsolatedUnavailable(settings: KodexAgentSettings): Boolean =
        settings.runner is AgentRunnerSettings.Gemini || settings.runner is AgentRunnerSettings.Responses
}

public class ModelResponse(public val finish: RequestFinish, public val batch: LocalToolBatch?)

/** Result of one total manual compaction step on an [LlmTurn]. */
public sealed interface ManualCompactionStepResult {
    public data class Compacted(public val commitIndex: Long) : ManualCompactionStepResult
    public data class Unchanged(public val reason: String) : ManualCompactionStepResult
}

/** Which unified `TurnRunner` safepoint triggered automatic context maintenance. */
public enum class AutoMaintenancePoint {
    /** Confirmed Final reply before exiting the turn (never wakes an already-parked Completed session). */
    BeforeExitAfterFinal,

    /** Before appending an inbound Steer to history (estimates existing window + incoming Steer cost). */
    BeforeConsumeSteer,

    /** After settling a tool batch or wait group (preserves complete call/result groups). */
    AfterWorkSettled,
}

/** Outcome of one transparent automatic context-maintenance attempt owned by `TurnRunner`. */
public enum class AutoMaintenanceOutcome {
    /** No maintenance needed or safely skipped (Disabled, ACP, empty, blocked, offline, budget/no-improvement). */
    NoOp,

    /** Wrote a transparent top-level checkpoint without `Resume()` or `Completed.Success`. */
    Compacted,
}

/** Costs are comparable only within the same model binding and estimation method. */
public data class MaintenanceCostDomain(
    public val protocol: String,
    public val providerId: String,
    public val generation: String?,
    public val model: String,
    public val estimator: String,
)

/**
 * Minimal cross-refreeze recovery & compaction budget owned by `TurnRunner` per origin group and
 * revert clock. Survives window replacements and sampling yields without resetting on refreeze.
 */
public class AutoMaintenanceBudget {
    public var handoffWrites: Int = 0
    /** Commit index of the most recent local handoff written under this budget, if any. */
    public var lastHandoffIndex: Long? = null
    public var primaryCompactionAttempted: Boolean = false
    public var usingHistoryHandoff: Boolean = false
    public var cipherRecoveryAttempted: Boolean = false
    public val rejectedCosts: MutableMap<MaintenanceCostDomain, Long> = mutableMapOf()
    public var lastNoImprovementKey: String? = null
}

/**
 * Opaque provider-owned state carried exclusively by `TurnRunner` across bounded steps of one
 * logical sampling operation. Cleared whenever `TurnRunner` handles a control, runs tools, sees
 * unexpected frontier drift, or exits the turn.
 */
public interface SamplingContinuation

/** Why a single provider sampling step yielded back to the `TurnRunner` safepoint. */
public enum class SamplingYieldReason {
    /** Context maintenance replaced the active window (compaction or handoff). */
    WindowMaintenance,

    /** Protocol recovery retired an invalid cursor or session state before retrying. */
    ProtocolRecovery,

    /** A retryable failure requested a bounded backoff wait before re-entering the safepoint. */
    RetryBackoff,
}

/** Result of one bounded sampling step returned to `TurnRunner` for arbitration and scheduling. */
public sealed interface SamplingOutcome {
    /** The attempt finished with a confirmed response, skip, deferral, or cooperative yield. */
    public data class Finished(public val response: ModelResponse) : SamplingOutcome

    /**
     * One maintenance, protocol-recovery, or retry-backoff step completed and yields back to the
     * `TurnRunner` safepoint before any subsequent request may be authorized.
     */
    public data class Yield(
        public val reason: SamplingYieldReason,
        public val attempted: Boolean = false,
        public val retryDelayMs: Long? = null,
        public val continuation: SamplingContinuation? = null,
    ) : SamplingOutcome {
        init {
            require(retryDelayMs == null || retryDelayMs >= 0L) {
                "retryDelayMs must be non-negative: $retryDelayMs"
            }
        }
    }
}

/** Created only after the request confirms its own ordinary calls at the original frontier. */
public abstract class LocalToolBatch internal constructor() {
    public abstract val originalBatch: List<PendingRecord>
    public abstract fun confirmTerminalBinding(original: PendingSpawnTerminal, updatedPending: PendingSpawnTerminal)

    /** Records a fenced `PendingPatch` dispatch-state transition (`NotDispatched <-> MayHaveRun`) on this batch. */
    public open fun confirmPatchTransition(original: PendingPatch, updatedPending: PendingPatch) {}

    public abstract suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Long
}

public expect fun visibleToolSpecs(handlers: List<ToolSpec>): List<ToolSpec>

public interface LlmTurn : AutoCloseable {
    public suspend fun beforeConsumeSteer(settings: KodexAgentSettings, controlsVersion: Long): SteerPreflightResult
    public suspend fun requestLlm(
        settings: KodexAgentSettings,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        workspacePrefix: AgentContextPrefixSource,
    ): ModelResponse

    /**
     * Executes at most one bounded sampling step and returns the decision to `TurnRunner`.
     * Implementations that do not override this delegate once to [requestLlm].
     */
    public suspend fun requestLlmStep(
        settings: KodexAgentSettings,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        workspacePrefix: AgentContextPrefixSource,
        continuation: SamplingContinuation? = null,
    ): SamplingOutcome = SamplingOutcome.Finished(
        requestLlm(settings, turn, prefix, workspacePrefix),
    )

    public suspend fun requestLlmStep(
        settings: KodexAgentSettings,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        workspacePrefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
        budget: AutoMaintenanceBudget?,
    ): SamplingOutcome = requestLlmStep(settings, turn, prefix, workspacePrefix, continuation)

    /**
     * Evaluates and optionally applies one transparent automatic context-maintenance checkpoint
     * at [point] without writing `Resume()`, `Completed.Success`, or manual compaction receipts.
     */
    public suspend fun maintainContext(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        workspacePrefix: AgentContextPrefixSource,
        point: AutoMaintenancePoint,
        budget: AutoMaintenanceBudget,
        incomingEvents: List<AgentCommit.Steerable> = emptyList(),
    ): AutoMaintenanceOutcome = AutoMaintenanceOutcome.NoOp

    /** Releases or finalizes provider diagnostics when `TurnRunner` drops an unfinished [continuation]. */
    public suspend fun abandonSampling(continuation: SamplingContinuation) {}

    public suspend fun compact(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        commandId: String,
        checkpoint: CheckpointCommit,
    ): Long

    public suspend fun compactManual(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        commandId: String,
        checkpoint: CheckpointCommit,
        interruptedPending: Boolean = false,
        settledPendingCommits: List<AgentCommit.CompletedTool> = emptyList(),
        compactionResumeIntent: ResumeIntent? = null,
    ): ManualCompactionStepResult =
        ManualCompactionStepResult.Compacted(compact(settings, prefix, commandId, checkpoint))

    public suspend fun reconfigure(
        frontier: MainTrackFrontier,
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        prefixSource: AgentContextPrefixSource,
        frozenPending: List<PendingRecord>,
        settled: List<AgentCommit.CompletedTool>,
        resume: Boolean,
        commandId: String,
        revalidateTarget: (suspend () -> Unit)? = null,
        resolvedPrevious: LlmConfig.Responses? = null,
        replayThrough: Long? = null,
    ): SwitchLlmResult

    public fun reset()
}
