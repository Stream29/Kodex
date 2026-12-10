package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class PatchHistoryItemViewModelImpl(
    override val index: Int,
    private val descriptor: HistoryItemDescriptor,
    private val context: HistoryItemLoadContext,
) : PatchHistoryItemViewModel, ReleasableHistoryItem {
    private val patchEvent: StablePatch?
    val historyCallId: String? get() = patchEvent?.callId
    private val header: PatchHistoryItemHeader?
    private val mutableState: MutableStateFlow<PatchHistoryItemState>

    init {
        var resolvedEvent: StablePatch? = null
        var resolvedHeader: PatchHistoryItemHeader? = null
        val initialState = try {
            val event = descriptor.event as? StablePatch
                ?: error("History item $index is not a patch tool.")
            val itemHeader = event.toHistoryHeader(descriptor.elapsed)
            resolvedEvent = event
            resolvedHeader = itemHeader
            if (context.isAcpExpanded(event.callId)) PatchHistoryItemState.Expanded(itemHeader, event)
            else PatchHistoryItemState.Collapsed(header = itemHeader)
        } catch (failure: Throwable) {
            context.logFailure(descriptor, failure)
            PatchHistoryItemState.Failed
        }
        patchEvent = resolvedEvent
        header = resolvedHeader
        mutableState = MutableStateFlow(initialState)
    }

    override val state: StateFlow<PatchHistoryItemState> = mutableState.asStateFlow()

    override fun expand() {
        val collapsed = mutableState.value as? PatchHistoryItemState.Collapsed ?: return
        val resolvedEvent = patchEvent ?: return
        if (context.isCurrent()) {
            mutableState.value = PatchHistoryItemState.Expanded(
                header = collapsed.header,
                event = resolvedEvent,
            )
        }
    }

    override fun collapse() {
        historyCallId?.let(context.clearAcpExpansion)
        release()
    }

    override fun release() {
        val current = mutableState.value as? PatchHistoryItemState.Expanded ?: return
        mutableState.value = PatchHistoryItemState.Collapsed(current.header)
    }
}
