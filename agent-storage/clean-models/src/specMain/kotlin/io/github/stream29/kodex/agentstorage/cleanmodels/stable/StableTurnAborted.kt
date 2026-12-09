package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Reason why a turn ended without producing a final assistant message. */
@Serializable
public enum class TurnAbortReason {
    @SerialName("cancelled")
    Cancelled,

    @SerialName("interrupted")
    Interrupted,

    @SerialName("failed")
    Failed,

    @SerialName("non_message_stop")
    NonMessageStop,
}

/**
 * Terminal index-timeline sealing commit recorded when a turn ends via cancellation,
 * interruption, unrecoverable error, or non-message stop reason.
 *
 * Closes any preceding work interval and marks the agent legally parked.
 */
@Serializable
@SerialName("turn_aborted")
public data class StableTurnAborted(
    public val reason: TurnAbortReason,
    public val message: String? = null,
    @SerialName("raw_stop_reason")
    public val rawStopReason: String? = null,
) : IndexCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> {
        val text = buildString {
            append("[Turn ended: ")
            append(
                when (reason) {
                    TurnAbortReason.Cancelled -> "cancelled"
                    TurnAbortReason.Interrupted -> "interrupted"
                    TurnAbortReason.Failed -> "failed"
                    TurnAbortReason.NonMessageStop -> rawStopReason?.takeIf { it.isNotBlank() } ?: "stopped"
                },
            )
            append("]")
            message?.takeIf { it.isNotBlank() }?.let {
                append(" ")
                append(it)
            }
        }
        return listOf(
            ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText(text)),
            ),
        )
    }
}
