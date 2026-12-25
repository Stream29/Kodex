package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val DefaultHistoryIndexCanRevertAndForkFlow: StateFlow<Boolean> =
    MutableStateFlow(true).asStateFlow()

private val DefaultHistoryIndexLoadFailureFlow: StateFlow<HistoryIndexLoadFailure?> =
    MutableStateFlow<HistoryIndexLoadFailure?>(null).asStateFlow()

public actual fun defaultHistoryIndexCanRevertAndForkState(): StateFlow<Boolean> =
    DefaultHistoryIndexCanRevertAndForkFlow

public actual fun defaultHistoryIndexLoadFailureState(): StateFlow<HistoryIndexLoadFailure?> =
    DefaultHistoryIndexLoadFailureFlow

public actual fun StableUserMessage.editableHistoryText(): String? = buildString {
    for (segment in content) when (segment) {
        is ContentItem.InputText -> append(segment.text)
        is ContentItem.OutputText -> append(segment.text)
        is ContentItem.InputImage -> return null
    }
}
