package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.isOrdinaryHistoryToolEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.getAndUpdate

internal class ToolHistoryItemViewModelImpl(
    override val index: Int,
    private val descriptor: HistoryItemDescriptor,
    private val context: HistoryItemLoadContext,
) : ToolHistoryItemViewModel, ReleasableHistoryItem {
    private val tool: ExpandableToolCommit?
    val historyCallId: String? get() = tool?.acpHistoryCallId()
    private val mutableState: MutableStateFlow<ToolHistoryItemState>
    private var observationJob: Job? = null

    init {
        var resolvedTool: ExpandableToolCommit? = null
        val initialState = try {
            val completed = descriptor.event as? ExpandableToolCommit
                ?: error("History item $index is not an expandable tool.")
            check(completed.isOrdinaryHistoryTool()) {
                "History item $index is not an ordinary tool."
            }
            val itemHeader = completed.toHistoryHeader(descriptor.elapsed, context.environmentNames.value)
            resolvedTool = completed
            if (completed.acpHistoryCallId()?.let(context.isAcpExpanded) == true) {
                ToolHistoryItemState.Expanded(itemHeader, completed)
            } else ToolHistoryItemState.Collapsed(header = itemHeader)
        } catch (failure: Throwable) {
            context.logFailure(descriptor, failure)
            ToolHistoryItemState.Failed
        }
        tool = resolvedTool
        mutableState = MutableStateFlow(initialState)
        if (resolvedTool is StableSetCwd) {
            observationJob = context.launch {
                context.environmentNames.collectLatest { names ->
                    if (!context.isCurrent()) return@collectLatest
                    val updatedHeader = resolvedTool.toHistoryHeader(descriptor.elapsed, names)
                    mutableState.getAndUpdate { current ->
                        when (current) {
                            is ToolHistoryItemState.Collapsed -> ToolHistoryItemState.Collapsed(updatedHeader)
                            is ToolHistoryItemState.Expanded -> ToolHistoryItemState.Expanded(updatedHeader, current.event)
                            ToolHistoryItemState.Failed -> current
                        }
                    }
                }
            }
        }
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
        observationJob?.cancel()
        observationJob = null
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
    is StableSetCwd -> callId
    is StableImageGenerationCall, is StableServerToolSearch, is StableWebSearchCall -> null
}
