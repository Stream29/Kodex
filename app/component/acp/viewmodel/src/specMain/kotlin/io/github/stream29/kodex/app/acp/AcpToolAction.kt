package io.github.stream29.kodex.app.acp

import kotlin.time.Instant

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
