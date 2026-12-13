package io.github.stream29.kodex.app.history.contract

import io.github.stream29.kodex.openai.MessagePhase

public actual fun HistoryStreamingItem.belongsToOpenMessageCommit(): Boolean = when (this) {
    HistoryStreamingItem.Started, HistoryStreamingItem.Compacting -> true
    is HistoryStreamingItem.Output -> typed?.parts?.none {
        it is HistoryStreamingPart.Message && it.phase != MessagePhase.Commentary
    } ?: (kind != HistoryStreamingKind.Message && kind != HistoryStreamingKind.AgentMessage)
}
