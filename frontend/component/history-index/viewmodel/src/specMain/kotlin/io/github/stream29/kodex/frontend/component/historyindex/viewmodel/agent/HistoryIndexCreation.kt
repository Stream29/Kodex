package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexDependencies
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import kotlinx.coroutines.CoroutineScope

public expect fun createHistoryIndexViewModel(
    dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
): HistoryIndexViewModel

internal expect fun StableAskUserEvent.toRequestUserInputDetail(): String
