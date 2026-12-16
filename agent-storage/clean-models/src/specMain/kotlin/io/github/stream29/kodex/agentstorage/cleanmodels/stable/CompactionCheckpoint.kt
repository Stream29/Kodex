package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Self-contained context-window boundary checkpoint.
 *
 * Replay starts directly from the latest [CompactionCheckpoint] without scanning earlier commits.
 */
@Serializable
public sealed interface CompactionCheckpoint : IndexCommit {
    public val retainedItems: List<CompactionRetainedItem>
    public val handoff: SwitchBoundary?
    public val resume: Boolean
}

/**
 * Plaintext summary compaction checkpoint used by local summary compaction,
 * cross-provider / cross-runner handoffs, and native ACP compaction.
 */
@Serializable
@SerialName("summary_compaction")
public data class StableSummaryCompaction(
    public val summary: String,
    @SerialName("retained_items")
    override val retainedItems: List<CompactionRetainedItem> = emptyList(),
    override val handoff: SwitchBoundary? = null,
    override val resume: Boolean = true,
) : CompactionCheckpoint {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        buildList {
            for (item: AgentCommit in retainedItems) {
                addAll(item.toResponseHistoryItems())
            }
            if (summary.isNotBlank()) {
                add(
                    ResponseItem.Message(
                        role = if (handoff?.readHistory == true) MessageRole.Developer else MessageRole.User,
                        content = listOf(
                            ContentItem.InputText(
                                if (handoff?.readHistory == true) summary else "[Context Summary]\n$summary",
                            ),
                        ),
                    ),
                )
            }
        }
}
