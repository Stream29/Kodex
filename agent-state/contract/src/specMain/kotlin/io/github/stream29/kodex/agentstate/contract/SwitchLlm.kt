package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice

/** An in-memory view of the existing runner cursor. Runner settings remain its durable authority. */
public sealed interface ProviderContinuation {
    public data class Responses(
        public val turnState: String?,
        public val previousResponseId: String?,
    ) : ProviderContinuation {
        init {
            require(turnState != null || previousResponseId != null)
        }
    }

    public data class Acp(public val externalSessionId: String) : ProviderContinuation
}

public val AgentRunnerSettings.providerContinuation: ProviderContinuation?
    get() = when (this) {
        is AgentRunnerSettings.Responses -> if (turnState == null && previousResponseId == null) {
            null
        } else {
            ProviderContinuation.Responses(turnState, previousResponseId)
        }
        is AgentRunnerSettings.Acp -> externalSessionId?.let { ProviderContinuation.Acp(it) }
    }

/** Sets only the provider cursor. Null explicitly invalidates it; a different protocol is invalid. */
public fun AgentRunnerSettings.withProviderContinuation(continuation: ProviderContinuation?): AgentRunnerSettings =
    when (this) {
        is AgentRunnerSettings.Responses -> {
            val cursor = continuation?.let {
                require(it is ProviderContinuation.Responses)
                it
            }
            copy(turnState = cursor?.turnState, previousResponseId = cursor?.previousResponseId)
        }
        is AgentRunnerSettings.Acp -> {
            val cursor = continuation?.let {
                require(it is ProviderContinuation.Acp)
                it
            }
            copy(externalSessionId = cursor?.externalSessionId)
        }
    }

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
    public val expectedEpoch: Long? = null,
    public val responsesOptions: ResponsesExecutionOptions? = null,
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
    PendingTools,
    UnansweredAsk,
    TargetUnavailable,
    MigrationFailed,
    Unsupported,
}

/**
 * Target-side continuation and direct replay checks. Replay inputs are the source's active
 * window (checkpoint plus later commits, in order), not its full history.
 * No method calls the source provider, runs recorded tools, or writes to Agent history.
 */
public interface SwitchCodec {
    /** Requires compatible protocol, binding and cursor identity; unknown identity is not reusable. */
    public suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean

    /**
     * Returns a known replay rejection or null if the target can attempt ordinary replay.
     * [nativeCheckpointProviderId] is the recorded binding when the active native checkpoint was written.
     */
    public suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? = if (canReplayDirectly(window, target)) null else SwitchReplayRejection(
        SwitchReplayFailure.IncompatibleHistory,
        "The target cannot replay the active history window.",
    )

    /** Legacy adapter for providers that have not implemented [validateReplay]. */
    public suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean = false

    /** Legacy adapter entry point. Never called by an explicit switch. */
    public suspend fun repairForReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
    ): StableSummaryCompaction? = null

    /** Legacy adapter entry point. Never called by an explicit switch. */
    public suspend fun summarize(window: List<AgentCommit>, target: SwitchLlmRequest): StableSummaryCompaction? = null
}
