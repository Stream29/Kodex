package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val UnavailableContextInspectionStateFlow: StateFlow<ContextInspectionState> =
    MutableStateFlow(ContextInspectionState()).asStateFlow()

private object UnavailableContextInspectionViewModel : ContextInspectionViewModel {
    override val state: StateFlow<ContextInspectionState> = UnavailableContextInspectionStateFlow

    override fun openPanel() = Unit
    override fun closePanel() = Unit
    override fun setReadingPaused(paused: Boolean, activeOverviewResume: Boolean) = Unit
    override fun retryAxis() = Unit
    override fun retryCurrentSources() = Unit
    override fun expireCurrentSourcesIfNeeded(): Boolean = false

    override suspend fun readHistoryHover(
        directory: ContextInspectionDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextInspectionHoverResult = ContextInspectionHoverResult.StaleOrSuperseded

    override suspend fun readCurrentSourceHover(
        snapshotRevision: Long,
        index: Int,
        block: Int?,
    ): ContextInspectionHoverResult = ContextInspectionHoverResult.StaleOrSuperseded

    override fun cancelHoverReads() = Unit
    override fun close() = Unit
}

internal actual fun defaultUnavailableContextInspectionViewModel(): ContextInspectionViewModel =
    UnavailableContextInspectionViewModel
