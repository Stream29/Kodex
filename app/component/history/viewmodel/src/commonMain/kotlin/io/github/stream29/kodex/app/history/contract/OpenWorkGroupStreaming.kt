package io.github.stream29.kodex.app.history.contract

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
            val parts = if (rawParts.zipWithNext().all { (a, b) -> a.partIndex <= b.partIndex }) {
                rawParts
            } else {
                rawParts.sortedBy { it.partIndex }
            }
            if (parts.isEmpty()) {
                emptyList()
            } else {
                buildList {
                    val pendingWork = mutableListOf<HistoryStreamingPart>()
                    var lastMessagePartIndex: UInt? = null
                    var previousPart: HistoryStreamingPart? = null

                    fun flushWork() {
                        if (pendingWork.isNotEmpty()) {
                            add(HistoryStreamingSegment.Work(pendingWork.toList(), lastMessagePartIndex))
                            pendingWork.clear()
                        }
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
        }
    }
}

public actual fun HistoryStreamingItem.hasLeadingOpenWork(): Boolean = when (val first = projectSegments().firstOrNull()) {
    is HistoryStreamingSegment.LeadingStatus -> true
    is HistoryStreamingSegment.Work -> first.afterMessagePartIndex == null
    is HistoryStreamingSegment.Message, null -> false
}
