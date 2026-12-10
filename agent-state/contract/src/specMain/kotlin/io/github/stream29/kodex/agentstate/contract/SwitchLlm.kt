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
    /** [compacted] means a new replay checkpoint was committed, including a repair-only checkpoint. */
    public data class Applied(
        public val commitIndex: Int,
        public val compacted: Boolean,
        public val continuationReused: Boolean,
    ) : SwitchLlmResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String? = null,
    ) : SwitchLlmResult
}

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
 * Target-side compatibility decisions, tried in declaration order. Replay inputs are the
 * source's active window (checkpoint plus later commits, in order), not its full history.
 * No method calls the source provider, runs recorded tools, or writes to Agent history.
 */
public interface SwitchCodec {
    /** Requires compatible protocol, binding and cursor identity; unknown identity is not reusable. */
    public suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean

    /** The target can replay the entire active window without loss and within its context budget. */
    public suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean

    /**
     * Returns a self-contained, target-compatible replay checkpoint within budget, or null to try
     * [summarize]. Drops incompatible opaque items and removes tool call/result pairs together.
     * It may retain an existing plaintext summary but does not generate a new one.
     */
    public suspend fun repairForReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
    ): StableSummaryCompaction?

    /** Produces a best-effort plaintext checkpoint for the target, or null when migration fails. */
    public suspend fun summarize(window: List<AgentCommit>, target: SwitchLlmRequest): StableSummaryCompaction?
}
