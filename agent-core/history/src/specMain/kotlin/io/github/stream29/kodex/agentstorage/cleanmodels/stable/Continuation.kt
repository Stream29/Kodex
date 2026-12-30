package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Shared `Continuation.Invalid.reason` written when `switchLlm` leaves an active continuation without reuse. */
public const val SwitchLlmInvalidationReason: String = "switch_llm"

/** Shared `Continuation.Invalid.reason` written when dirty cancellation fences an ACP cursor. */
public const val CancelUnfencedInvalidationReason: String = "cancel_unfenced"

/** Shared `Continuation.Invalid.reason` written when a fresh online bridge confirms an ACP session is missing. */
public const val ExternalSessionMissingInvalidationReason: String = "external_session_missing"

/** Shared `Continuation.Invalid.reason` written when summary compaction drops an ACP cursor. */
public const val CompactionSummaryInvalidationReason: String = "compaction_summary"

/**
 * Shared `Continuation.Invalid.reason` written when local compaction or safe window replacement
 * detaches an ACP cursor while keeping handed-over native asks answerable (`Unbind`) and
 * withdrawing non-handed-over asks (diff from cursor `C`).
 */
public const val CompactionDetachInvalidationReason: String = "compaction_detach"

/** Only the last continuation strictly after the last compaction can be reused. */
@Serializable
public sealed interface Continuation : AgentCommit {
    @Serializable
    @SerialName("Continuation.Invalid")
    public data class Invalid(
        public val reason: String? = null,
        public val historyUpperBound: Long? = null,
    ) : Continuation {
        init { require(historyUpperBound == null || historyUpperBound >= 0L) }
    }

    @Serializable
    @SerialName("Continuation.Responses")
    public data class Responses(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val cwd: AgentCwd,
        public val turnState: String? = null,
        public val previousResponseId: String? = null,
    ) : Continuation {
        init {
            require(providerId.isNotBlank()) { "Responses continuation providerId must not be blank." }
            require(turnState != null || previousResponseId != null) {
                "Responses continuation requires turnState or previousResponseId."
            }
        }
    }

    @Serializable
    @SerialName("Continuation.Gemini")
    public data class Gemini(
        public val interactionId: String,
        public val scope: String,
        /** Digest of the exact durable input and output projected through the cursor row. */
        public val historyDigest: String,
    ) : Continuation

    @Serializable
    @SerialName("Continuation.Acp")
    public data class Acp(
        public val clientConfigId: String,
        public val cwd: AgentCwd,
        public val externalSessionId: String,
        /**
         * Highest commit index known to have been dispatched on this external ACP session, or `null`
         * when no prompt has been dispatched.
         */
        public val lastDispatchedCommitIndex: Long? = null,
        /**
         * Per-request wait set: `null` for legacy cursors (fall back to whole-session matching),
         * empty set on dispatch `C` before handover, or the exact observed [AskId]s this request
         * parked waiting on at handover `H`.
         */
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val waitingForAskIds: Set<AskId>? = null,
    ) : Continuation {
        init {
            require(clientConfigId.isNotBlank()) { "ACP continuation clientConfigId must not be blank." }
            require(externalSessionId.isNotBlank()) { "ACP continuation externalSessionId must not be blank." }
            require(lastDispatchedCommitIndex == null || lastDispatchedCommitIndex >= 0) {
                "ACP continuation lastDispatchedCommitIndex must be >= 0: $lastDispatchedCommitIndex"
            }
        }
    }
}

/** The caller selects the latest continuation and checkpoint independently. Legacy Responses cursors never activate. */
public fun IndexedAgentCommit.activeContinuationAfter(checkpoint: HistoryPosition?): Continuation? {
    val candidate = commit as Continuation
    return candidate.takeIf {
        it !is Continuation.Invalid && it !is Continuation.Responses && (checkpoint == null || position > checkpoint)
    }
}
