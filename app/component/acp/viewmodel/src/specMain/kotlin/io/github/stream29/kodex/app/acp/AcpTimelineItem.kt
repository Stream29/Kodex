package io.github.stream29.kodex.app.acp

import kotlin.time.Instant

/** Stable row identity is the sequence of its first persisted record. */
public sealed interface AcpTimelineItem {
    public val seq: Int
    public val createdAt: Instant?

    /** Delta from the previous visible event, including individual tool actions. */
    public val elapsedLabel: String?

    public data class User(
        public override val seq: Int,
        public val text: String,
        public val imageCount: Int,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class Assistant(
        public override val seq: Int,
        public val text: String,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class Thought(
        public override val seq: Int,
        public val text: String,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class ToolGroup(
        public override val seq: Int,
        public val actions: List<AcpToolAction>,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class Plan(
        public override val seq: Int,
        public val entries: List<AcpPlanEntry>,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class Error(
        public override val seq: Int,
        public val message: String,
        public override val createdAt: Instant? = null,
        public override val elapsedLabel: String? = null,
    ) : AcpTimelineItem
    public data class TurnDivider(
        public override val seq: Int,
        public val durationLabel: String,
        public val stopReason: String?,
        public override val createdAt: Instant? = null,
    ) : AcpTimelineItem {
        public override val elapsedLabel: String? get() = null
    }
}

public data class AcpToolAction(
    public val seq: Int,
    public val title: String,
    public val status: String?,
    public val toolName: String? = null,
    public val kind: String? = null,
    public val inputSummary: String? = null,
    public val detailJson: String? = null,
    public val createdAt: Instant? = null,
    public val elapsedLabel: String? = null,
)

public data class AcpPlanEntry(public val content: String, public val status: String?)

public inline val AcpToolAction.displayLabel: String
    get() = listOfNotNull(title, kind ?: toolName, inputSummary)
        .map { it.lineSequence().first() }.distinct().joinToString(" · ")

public inline val AcpToolAction.statusMark: String
    get() = when (status) {
        "completed" -> "✓"
        "failed" -> "✕"
        "in_progress", "running" -> "→"
        else -> "•"
    }

public inline val AcpPlanEntry.checklistLabel: String
    get() = when (status) {
        "completed" -> "[✓]"
        "in_progress" -> "[→]"
        else -> "[ ]"
    } + " $content"
