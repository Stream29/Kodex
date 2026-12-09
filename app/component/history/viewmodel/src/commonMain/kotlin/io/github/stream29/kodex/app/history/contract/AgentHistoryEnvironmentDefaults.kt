package io.github.stream29.kodex.app.history.contract

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val EmptyHistoryEnvironmentNamesFlow: StateFlow<Map<String, String>> =
    MutableStateFlow<Map<String, String>>(emptyMap()).asStateFlow()

private val DefaultCanRevertAndForkFlow: StateFlow<Boolean> =
    MutableStateFlow(true).asStateFlow()

public actual fun defaultHistoryEnvironmentNamesState(): StateFlow<Map<String, String>> =
    EmptyHistoryEnvironmentNamesFlow

public actual fun defaultHistoryCanRevertAndForkState(): StateFlow<Boolean> =
    DefaultCanRevertAndForkFlow
