package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val SwitchLlmInvalidationReason: String = "switch_llm"
public const val CancelUnfencedInvalidationReason: String = "cancel_unfenced"
public const val ExternalSessionMissingInvalidationReason: String = "external_session_missing"
public const val CompactionSummaryInvalidationReason: String = "compaction_summary"
public const val CompactionDetachInvalidationReason: String = "compaction_detach"

/**
 * A stored cursor is not permission to send. Only Gemini may reuse a successful
 * interaction, after checking its domain and the exact projected history digest.
 * Responses continuation is scoped to the current connection. ACP uses its own private row.
 */
@Serializable
public sealed interface Continuation : AgentCommit {
    @Serializable
    @SerialName("Continuation.Invalid")
    public data class Invalid(public val reason: String? = null) : Continuation

    @Serializable
    @SerialName("Continuation.Gemini")
    public data class Gemini(
        public val interactionId: String,
        public val scope: String,
        public val historyDigest: String,
    ) : Continuation {
        init {
            require(interactionId.isNotBlank() && scope.isNotBlank() && historyDigest.isNotBlank())
        }
    }
}

/** Only the latest continuation can win; a revocation is never skipped in search of an older ID. */
public fun IndexedAgentCommit.activeContinuationAfter(checkpoint: HistoryPosition?): Continuation.Gemini? =
    if (checkpoint == null || position > checkpoint) commit as? Continuation.Gemini else null
