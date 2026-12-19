package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.ChildMatch
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

internal sealed interface SubagentReturnAnchorResult {
    data class Found(val index: Long, val revertClock: RevertClock, val partIndex: Int) : SubagentReturnAnchorResult
    data class Missing(val checkedThrough: Long) : SubagentReturnAnchorResult
    data object Invalidated : SubagentReturnAnchorResult
    data class ReadFailed(val cause: Throwable) : SubagentReturnAnchorResult
}

/** Every continuation belongs to the same parent, clock and upper boundary. */
internal suspend fun findSubagentReturnAnchor(
    projection: HistoryProjectionPort, childAgentId: AgentId, event: ChildKind,
    atHead: TimelineHead = projection.currentHead(), afterExclusive: Long = 0L,
    isBound: () -> Boolean,
): SubagentReturnAnchorResult {
    suspend fun current(): Boolean {
        currentCoroutineContext().ensureActive()
        return isBound() && projection.currentHead().revertClock == atHead.revertClock
    }
    try {
        if (!current()) return SubagentReturnAnchorResult.Invalidated
        if (atHead.headIndex <= afterExclusive) return SubagentReturnAnchorResult.Missing(afterExclusive)
        var before: Row? = null
        while (true) {
            val result = projection.read(
                AgentHistoryQuery.ChildEvent(atHead, childAgentId, event, afterExclusive, before),
            ) as AgentHistoryResult.ChildEvent
            if (!current()) return SubagentReturnAnchorResult.Invalidated
            check(result.head == atHead) { "Child event returned a different history boundary." }
            val last = before?.commitIndex?.minus(1) ?: atHead.headIndex
            when (val match = result.match) {
                is ChildMatch.Matched -> return SubagentReturnAnchorResult.Found(
                    match.row.commitIndex, atHead.revertClock, match.row.partIndex,
                )
                is ChildMatch.ScanBudgetReached -> {
                    check(match.resumeCursor > afterExclusive && match.resumeCursor <= last &&
                        result.checkedThrough == afterExclusive) { "Invalid child event continuation." }
                    before = Row(match.resumeCursor, 0)
                }
                ChildMatch.NotFound -> {
                    check(result.checkedThrough == last) { "Incomplete child event prefix." }
                    // Exhausting the prefix also closes every already checked suffix.
                    return SubagentReturnAnchorResult.Missing(atHead.headIndex)
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RevertClockMismatchException) {
        return SubagentReturnAnchorResult.Invalidated
    } catch (_: AgentNotFound) {
        return SubagentReturnAnchorResult.Invalidated
    } catch (failure: Throwable) {
        if (failure is Error) throw failure
        return if (!current()) SubagentReturnAnchorResult.Invalidated else SubagentReturnAnchorResult.ReadFailed(failure)
    }
}

internal fun HistoryProjectionPort.observeSubagentCompletionAnchor(
    childAgentId: AgentId, isBound: () -> Boolean,
): Flow<Boolean> = flow {
    var observedClock: RevertClock? = null
    var checkedThrough = 0L
    var found = false
    head.collect { position ->
        if (position.revertClock != observedClock) {
            observedClock = position.revertClock
            checkedThrough = 0L
            found = false
            emit(false)
        }
        if (!found && position.headIndex > checkedThrough) {
            when (val result = findSubagentReturnAnchor(
                this@observeSubagentCompletionAnchor, childAgentId, ChildKind.Completion, position, checkedThrough, isBound,
            )) {
                is SubagentReturnAnchorResult.Found -> {
                    found = result.revertClock == currentHead().revertClock && isBound()
                    emit(found)
                }
                is SubagentReturnAnchorResult.Missing -> checkedThrough = result.checkedThrough
                else -> Unit
            }
        }
    }
}.distinctUntilChanged()
