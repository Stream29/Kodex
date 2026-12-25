package io.github.stream29.kodex.app.history.contract

/** Read-only ordered parts owned by one stream fold snapshot; segments are derived lazily once per snapshot. */
internal class OrderedStreamingParts(
    private val parts: List<HistoryStreamingPart>,
) : AbstractList<HistoryStreamingPart>() {
    override val size: Int get() = parts.size

    override fun get(index: Int): HistoryStreamingPart = parts[index]

    internal val segments: List<HistoryStreamingSegment> by lazy {
        orderedStreamingSegments(parts)
    }
}

private fun orderedStreamingSegments(parts: List<HistoryStreamingPart>): List<HistoryStreamingSegment> {
    if (parts.isEmpty()) return emptyList()
    return buildList {
        val pendingWork = mutableListOf<HistoryStreamingPart>()
        var lastMessagePartIndex: UInt? = null
        var previousPart: HistoryStreamingPart? = null

        fun flushWork() {
            if (pendingWork.isEmpty()) return
            add(
                HistoryStreamingSegment.Work(
                    parts = buildList { addAll(pendingWork) },
                    afterMessagePartIndex = lastMessagePartIndex,
                ),
            )
            pendingWork.clear()
        }

        for (part in parts) {
            when (part) {
                is HistoryStreamingPart.Message -> {
                    flushWork()
                    add(
                        HistoryStreamingSegment.Message(
                            part = part,
                            showHeading = previousPart !is HistoryStreamingPart.Message,
                        ),
                    )
                    lastMessagePartIndex = part.partIndex
                }
                is HistoryStreamingPart.Reasoning,
                is HistoryStreamingPart.ToolCall,
                    -> pendingWork += part
            }
            previousPart = part
        }
        flushWork()
    }
}

public actual fun HistoryStreamingItem.projectSegments(): List<HistoryStreamingSegment> = when (this) {
    HistoryStreamingItem.Started,
    HistoryStreamingItem.Compacting,
        -> listOf(HistoryStreamingSegment.LeadingStatus(this))
    is HistoryStreamingItem.Output -> {
        val currentTyped = typed
        if (currentTyped == null) {
            when (kind) {
                HistoryStreamingKind.Message,
                HistoryStreamingKind.AgentMessage,
                    -> listOf(HistoryStreamingSegment.Message(part = null, showHeading = true))
                HistoryStreamingKind.Reasoning,
                HistoryStreamingKind.ToolCall,
                HistoryStreamingKind.Unknown,
                    -> listOf(HistoryStreamingSegment.Work(parts = emptyList(), afterMessagePartIndex = null))
            }
        } else {
            val rawParts = currentTyped.parts
            when (rawParts) {
                is OrderedStreamingParts -> rawParts.segments
                else -> orderedStreamingSegments(rawParts.sortedBy { it.partIndex })
            }
        }
    }
}

public actual val HistoryStreamingOutput.kind: HistoryStreamingKind
    get() = when (parts.lastOrNull()) {
        is HistoryStreamingPart.Message -> HistoryStreamingKind.Message
        is HistoryStreamingPart.Reasoning -> HistoryStreamingKind.Reasoning
        is HistoryStreamingPart.ToolCall -> HistoryStreamingKind.ToolCall
        null -> HistoryStreamingKind.Unknown
    }

public actual fun HistoryStreamingItem.hasLeadingOpenWork(): Boolean = when (val first = projectSegments().firstOrNull()) {
    is HistoryStreamingSegment.LeadingStatus -> true
    is HistoryStreamingSegment.Work -> first.afterMessagePartIndex == null
    is HistoryStreamingSegment.Message, null -> false
}
