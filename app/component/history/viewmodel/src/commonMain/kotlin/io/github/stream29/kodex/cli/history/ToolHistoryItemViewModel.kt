package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.isOrdinaryHistoryToolEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class ToolHistoryItemViewModelImpl(
    override val index: Int,
    private val descriptor: HistoryItemDescriptor,
    private val context: HistoryItemLoadContext,
) : ToolHistoryItemViewModel, ReleasableHistoryItem {
    private val tool: ExpandableToolCommit?
    val historyCallId: String? get() = tool?.acpHistoryCallId()
    private val mutableState: MutableStateFlow<ToolHistoryItemState>

    init {
        var resolvedTool: ExpandableToolCommit? = null
        val initialState = try {
            val completed = descriptor.event as? ExpandableToolCommit
                ?: error("History item $index is not an expandable tool.")
            check(completed.isOrdinaryHistoryTool()) {
                "History item $index is not an ordinary tool."
            }
            val itemHeader = completed.toHistoryHeader(descriptor.elapsed)
            resolvedTool = completed
            if (completed.acpHistoryCallId()?.let(context.isAcpExpanded) == true) {
                ToolHistoryItemState.Expanded(itemHeader, completed)
            } else ToolHistoryItemState.Collapsed(header = itemHeader)
        } catch (failure: Throwable) {
            ToolHistoryItemState.Failed(context.reportFailure(descriptor, failure))
        }
        tool = resolvedTool
        mutableState = MutableStateFlow(initialState)
    }

    override val state: StateFlow<ToolHistoryItemState> = mutableState.asStateFlow()

    override fun expand() {
        val collapsed = mutableState.value as? ToolHistoryItemState.Collapsed ?: return
        val resolvedTool = tool ?: return
        if (context.isCurrent()) {
            mutableState.value = ToolHistoryItemState.Expanded(
                header = collapsed.header,
                event = resolvedTool,
            )
        }
    }

    override fun collapse() {
        historyCallId?.let(context.clearAcpExpansion)
        releaseDetails()
    }

    private fun releaseDetails() {
        val current = mutableState.value as? ToolHistoryItemState.Expanded ?: return
        mutableState.value = ToolHistoryItemState.Collapsed(current.header)
    }

    override fun release() {
        releaseDetails()
    }
}

internal fun ExpandableToolCommit.isOrdinaryHistoryTool(): Boolean = isOrdinaryHistoryToolEvent

private fun ExpandableToolCommit.acpHistoryCallId(): String? = when (this) {
    is StableAcpToolCall -> toolCallId
    is StableAwait -> callId
    is StableCommandExecution -> callId
    is StableFallbackJsonTool -> callId
    is StableInvalidToolCall -> callId
    is StablePatch -> callId
    is StableReadMedia -> callId
    is StableImageGenerationCall, is StableServerToolSearch, is StableWebSearchCall -> null
}
