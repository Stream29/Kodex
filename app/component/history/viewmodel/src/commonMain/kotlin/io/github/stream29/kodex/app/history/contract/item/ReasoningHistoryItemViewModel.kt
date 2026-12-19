package io.github.stream29.kodex.app.history.contract.item

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration

public actual fun ReasoningHistoryItemViewModel(
    index: Long, elapsed: Duration, summary: String,
): ReasoningHistoryItemViewModel = ReasoningItem(index, elapsed, summary)

private class ReasoningItem(
    override val index: Long,
    override val elapsed: Duration,
    override val summary: String,
) : ReasoningHistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }

    private val isExpanded = MutableStateFlow(false)
    override val expanded: StateFlow<Boolean> = isExpanded.asStateFlow()

    override fun toggleExpanded() {
        if (summary.isNotBlank()) isExpanded.update { !it }
    }
}
