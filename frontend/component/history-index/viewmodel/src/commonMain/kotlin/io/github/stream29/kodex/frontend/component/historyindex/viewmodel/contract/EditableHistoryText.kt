package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val DefaultHistoryIndexCanRevertAndForkFlow: StateFlow<Boolean> =
    MutableStateFlow(true).asStateFlow()

public actual fun defaultHistoryIndexCanRevertAndForkState(): StateFlow<Boolean> =
    DefaultHistoryIndexCanRevertAndForkFlow

internal inline fun List<ContentItem>.joinHistoryText(onImage: () -> String): String = buildString {
    for (segment in this@joinHistoryText) when (segment) {
        is ContentItem.InputText -> append(segment.text)
        is ContentItem.OutputText -> append(segment.text)
        is ContentItem.InputImage -> append(onImage())
    }
}

/**
 * @return Text content preserving whitespace and segment boundaries without separators,
 * or `null` when the message contains any [ContentItem.InputImage].
 */
public actual fun StableUserMessage.editableHistoryText(): String? =
    content.joinHistoryText { return null }
