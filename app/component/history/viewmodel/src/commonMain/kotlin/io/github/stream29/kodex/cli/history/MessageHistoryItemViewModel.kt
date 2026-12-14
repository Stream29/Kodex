package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import kotlinx.coroutines.CancellationException
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Instant

internal class MessageHistoryItemViewModelImpl(
    override val index: Int,
    private val descriptor: HistoryItemDescriptor,
    private val context: HistoryItemLoadContext,
) : MessageHistoryItemViewModel, ReleasableHistoryItem {
    private val mutableState: MutableStateFlow<MessageHistoryItemState> = MutableStateFlow(
        try {
            val message = descriptor.event as? AgentCommit.ConversationMessage
                ?: error("History item $index is not a conversation message.")
            MessageHistoryItemState.Ready(
                event = message,
                elapsed = descriptor.elapsed,
                turnDuration = descriptor.turnDuration,
            )
        } catch (failure: Throwable) {
            MessageHistoryItemState.Failed(context.reportFailure(descriptor, failure))
        },
    )

    override val rowKey: HistoryRowKey get() = descriptor.key
    override val state: StateFlow<MessageHistoryItemState> = mutableState.asStateFlow()

    override suspend fun readSubagentCreation(): IndexedAgentCommit? {
        val event = descriptor.event as? StableSubagentCompletedEvent ?: return null
        return try {
            context.findSubagentCreation(descriptor.key, event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (context.isCurrent()) context.reportFailure(descriptor, failure)
            throw failure
        }
    }

    override suspend fun readTimestamp(): Instant? {
        check(context.isCurrent()) { "History generation is no longer current." }
        return descriptor.createdAt.takeIf { it != Instant.DISTANT_PAST }
    }

    override fun release() = Unit
}
