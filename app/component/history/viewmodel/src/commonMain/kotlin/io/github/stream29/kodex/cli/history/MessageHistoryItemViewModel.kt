package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemElapsed
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemIndex
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Instant

internal class MessageHistoryItemViewModelImpl(
    override val index: Long,
    override val message: HistoryMessageEvent,
    private val descriptor: HistoryItemDescriptor,
    private val context: HistoryItemLoadContext,
) : MessageHistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(descriptor.elapsed)
        descriptor.turnDuration?.let(::requireHistoryItemElapsed)
    }

    override val rowKey: HistoryRowKey get() = descriptor.key
    override val elapsed: Duration get() = descriptor.elapsed
    override val turnDuration: Duration? get() = descriptor.turnDuration

    override suspend fun readSubagentCreation(): IndexedAgentCommit? {
        val event = (message as? HistoryMessageEvent.SubagentCompleted)?.commit ?: return null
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
}
