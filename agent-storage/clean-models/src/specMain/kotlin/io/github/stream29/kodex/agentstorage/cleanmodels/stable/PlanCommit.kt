package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Plan update commit on the index timeline (built-in `update_plan` or ACP plan update). */
@Serializable
public sealed interface PlanCommit : IndexCommit {
    public val arguments: UpdatePlanArgs
}

/**
 * Plan update emitted by an ACP turn driver.
 *
 * Intentionally does NOT implement [AgentCommit.CompletedTool] so built-in `update_plan`
 * tool-call pairing remains strict, while implementing [CompactionRetainedItem] so active
 * plans survive compaction and ACP -> Built-in handoffs.
 */
@Serializable
@SerialName("acp_plan_update")
public data class StableAcpPlanUpdate(
    override val arguments: UpdatePlanArgs,
) : PlanCommit, CompactionRetainedItem {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> {
        val text = buildString {
            append("[Plan Update]")
            arguments.explanation?.takeIf { it.isNotBlank() }?.let {
                append("\n")
                append(it)
            }
            for (step in arguments.plan) {
                append("\n- [")
                append(step.status.name.lowercase())
                append("] ")
                append(step.step)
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
