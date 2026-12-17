package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Provider-specific continuation cursor persisted in a [StableContinuation] commit.
 *
 * Unlike [AgentRunnerSettings], a continuation cursor lives on the `H_meta` timeline track
 * and carries positional validity semantics relative to compaction checkpoints, revert clock,
 * and subsequent model output.
 */
@Serializable
public sealed interface ContinuationCursor {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val cwd: AgentCwd,
        public val turnState: String? = null,
        public val previousResponseId: String? = null,
    ) : ContinuationCursor {
        init {
            require(providerId.isNotBlank()) { "Responses continuation providerId must not be blank." }
            require(turnState != null || previousResponseId != null) {
                "Responses continuation requires turnState or previousResponseId."
            }
        }
    }

    @Serializable
    @SerialName("gemini_interactions")
    public data class Gemini(
        public val interactionId: String,
        public val scope: String,
        /** Digest of the exact durable input and output projected through the cursor row. */
        public val historyDigest: String,
    ) : ContinuationCursor

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val cwd: AgentCwd,
        public val externalSessionId: String,
        /**
         * Highest commit index known to have been dispatched on this external ACP session, or `null`
         * for legacy v8 cursors whose dispatch watermark is unknown.
         */
        public val lastDispatchedCommitIndex: Int? = null,
    ) : ContinuationCursor {
        init {
            require(clientConfigId.isNotBlank()) { "ACP continuation clientConfigId must not be blank." }
            require(externalSessionId.isNotBlank()) { "ACP continuation externalSessionId must not be blank." }
            require(lastDispatchedCommitIndex == null || lastDispatchedCommitIndex >= 0) {
                "ACP continuation lastDispatchedCommitIndex must be >= 0: $lastDispatchedCommitIndex"
            }
        }
    }
}

/**
 * Persisted continuation-track commit (`H_meta`), never replayed as an ordinary message.
 */
@Serializable
public sealed interface ContinuationCommit : AgentCommit

/**
 * Records a provider continuation cursor bound to the [revertClock] active when it was written.
 */
@Serializable
@SerialName("continuation")
public data class StableContinuation(
    public val cursor: ContinuationCursor,
    public val revertClock: Long,
) : ContinuationCommit {
    init {
        require(revertClock >= 1L) { "revertClock must be >= 1: $revertClock" }
    }
}

/**
 * Explicit sentinel invalidating any preceding [StableContinuation] in the active window.
 */
@Serializable
@SerialName("continuation_invalid")
public data class StableContinuationInvalid(
    public val reason: String? = null,
) : ContinuationCommit
