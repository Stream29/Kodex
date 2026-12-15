package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice

/** Fields supplied by this change, before filling omissions from the current binding. */
public data class ResponsesExplicitFields(
    public val providerId: Boolean = true,
    public val model: Boolean = true,
    public val reasoningEffort: Boolean = true,
    public val serviceTier: Boolean = true,
)

/** Caller-controlled Responses options not carried by [AgentProviderConfig.Responses]. */
public data class ResponsesExecutionOptions(
    public val reasoningSummary: ReasoningSummary,
    public val reasoningContext: ReasoningContext,
    public val toolChoice: ToolChoice,
    public val parallelToolCalls: Boolean,
    public val include: Set<ResponseInclude>,
    public val text: TextControls,
    public val promptCacheKey: String?,
)

/**
 * A target binding and user settings, never a caller-supplied continuation, checkpoint or
 * window identity. If [responsesOptions] is absent, keep existing Responses options on a
 * same-protocol switch and use fresh defaults on entry from another protocol.
 */
public data class SwitchLlmRequest(
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val expectedRevertClock: RevertClock? = null,
    public val responsesOptions: ResponsesExecutionOptions? = null,
    public val explicit: ResponsesExplicitFields = ResponsesExplicitFields(),
) {
    init {
        require(responsesOptions == null || providerConfig is AgentProviderConfig.Responses)
    }
}

public sealed interface SwitchLlmResult {
    /** [compacted] is retained for compatibility; direct switches never compact. */
    public data class Applied(
        public val commitIndex: Int,
        public val compacted: Boolean,
        public val continuationReused: Boolean,
    ) : SwitchLlmResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String? = null,
        public val replayFailure: SwitchReplayFailure? = null,
    ) : SwitchLlmResult
}

public enum class SwitchReplayFailure {
    IncompatibleHistory,
    UnreadableNativeCheckpoint,
    ContextBudgetExceeded,
}

/** A target's known rejection of the input it would replay, not a compaction failure. */
public data class SwitchReplayRejection(
    public val reason: SwitchReplayFailure,
    public val detail: String,
)

public enum class SwitchLlmRejection {
    StaleEpoch,
    FrontierChanged,
    InvalidState,
    TargetUnavailable,
    MigrationFailed,
    Unsupported,
    AcpEnvironmentMismatch,
    InvalidWorkspace,
}

/**
 * Optional incremental continuation basis captured from frozen history plus any pending
 * settlement commits `delta` to be appended in the same switch transaction.
 */
public data class SwitchIncrementalReplay(
    public val continuation: ContinuationCursor,
    public val continuationTurnId: String?,
    public val suffix: List<AgentCommit>,
)

/**
 * Read-only replay input for [SwitchCodec.validateReplay]. Carries the complete projected
 * active window `W* = activeWindow(H<=T ++ delta)` together with an optional reusable
 * continuation basis so the target codec chooses full vs incremental projection identically
 * to its next real request.
 */
public data class SwitchReplayInput(
    public val window: List<AgentCommit>,
    public val incremental: SwitchIncrementalReplay? = null,
)

/**
 * Read-only preparation of durable settlement commits for active pending records before an
 * atomic switch commit. Must never write to storage, spawn terminals, or re-run tools.
 */
public fun interface SwitchPendingSettlementPreparer {
    public suspend fun prepare(
        frontier: MainTrackFrontier,
        pending: List<PendingRecord>,
    ): List<AgentCommit>
}

/**
 * Optional host-side pre-commit handoff executed only after the switch is confirmed non-no-op,
 * pending settlements are prepared, and [SwitchCodec.validateReplay] has succeeded — immediately
 * before the single fenced storage commit.
 */
public fun interface SwitchCommitPreparation {
    public suspend fun beforeCommit(
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: ContinuationCursor?,
        continuationReused: Boolean,
    ): SwitchCommitPreparationResult
}

/** Outcome of [SwitchCommitPreparation.beforeCommit]. */
public sealed interface SwitchCommitPreparationResult {
    public data class Ready(
        /**
         * Invoked in `NonCancellable` if the subsequent storage commit does not succeed.
         * [commitOutcomeUnknown] is `false` only when the commit is provably uncommitted
         * (e.g., fenced frontier/epoch rejection); `true` when the outcome is unknown.
         */
        public val onCommitFailed: (suspend (commitOutcomeUnknown: Boolean) -> Unit)? = null,
    ) : SwitchCommitPreparationResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String,
    ) : SwitchCommitPreparationResult
}

/**
 * Target-side continuation and direct replay checks. Replay inputs carry the projected active
 * window (checkpoint plus later commits and pending settlements, in order) and any reusable
 * incremental suffix basis. No method calls the source provider, runs recorded tools, or writes
 * to Agent history.
 */
public interface SwitchCodec {
    /** Requires compatible protocol, binding and cursor identity; unknown identity is not reusable. */
    public suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean

    /**
     * Returns a known replay rejection or null if the target can attempt ordinary replay.
     * [nativeCheckpointProviderId] is the recorded binding when the active native checkpoint was written.
     */
    public suspend fun validateReplay(
        replay: SwitchReplayInput,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection?
}
