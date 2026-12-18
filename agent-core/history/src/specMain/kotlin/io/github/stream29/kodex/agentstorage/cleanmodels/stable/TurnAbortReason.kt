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

internal fun StableError.stopHistoryItems(): List<ResponseItem.HistoryItem> {
    if (!modelVisible) return emptyList()
    val text = buildString {
        append("[Turn ended: ")
        append(
            when (requireNotNull(abortReason)) {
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
