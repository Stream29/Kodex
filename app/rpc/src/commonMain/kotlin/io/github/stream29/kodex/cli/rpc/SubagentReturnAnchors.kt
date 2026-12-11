package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

internal sealed interface SubagentReturnAnchorResult {
    data class Found(val index: Int, val revertClock: RevertClock) : SubagentReturnAnchorResult
    data object Missing : SubagentReturnAnchorResult
    data object Invalidated : SubagentReturnAnchorResult
    data class ReadFailed(val cause: Throwable) : SubagentReturnAnchorResult
}

/** Resolves a record on the supplied parent only. The caller revalidates the binding and clock before scrolling. */
internal suspend fun findSubagentReturnAnchor(
    storage: KodexAgentStorage, head: StateFlow<TimelineHead>, childAgentId: AgentId, type: AgentCommitType,
    range: IntRange = 0..Int.MAX_VALUE,
    isBound: () -> Boolean,
): SubagentReturnAnchorResult {
    require(type == AgentCommitType.EventSubagentCreated || type == AgentCommitType.EventSubagentCompleted)
    val position = head.value
    val clock = position.revertClock
    suspend fun isCurrent(): Boolean {
        currentCoroutineContext().ensureActive()
        return isBound() && head.value.revertClock == clock
    }

    return try {
        if (!isCurrent()) return SubagentReturnAnchorResult.Invalidated
        val types = setOf(type)
        var last = minOf(position.headIndex, range.last)
        while (last >= range.first) {
            val page = storage.getLastCommitsIn(range.first..last, types, AnchorPageSize, clock)
            if (!isCurrent()) return SubagentReturnAnchorResult.Invalidated
            if (page.isEmpty()) break
            val match = page.lastOrNull { row ->
                when (val commit = row.commit) {
                    is StableSubagentCreatedEvent -> type == AgentCommitType.EventSubagentCreated && commit.childAgentId == childAgentId
                    is StableSubagentCompletedEvent -> type == AgentCommitType.EventSubagentCompleted && commit.childAgentId == childAgentId
                    else -> false
                }
            }
            if (match != null) return SubagentReturnAnchorResult.Found(match.index, clock)
            if (page.asSequence().map { it.index }.distinct().count() < AnchorPageSize) break
            val oldest = page.first().index
            check(oldest in range.first..last) { "The parent history page did not advance." }
            last = oldest - 1
        }
        SubagentReturnAnchorResult.Missing
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RevertClockMismatchException) {
        SubagentReturnAnchorResult.Invalidated
    } catch (_: CacheNonceMismatch) {
        // Some transports still map the wire mismatch to the old exception.
        SubagentReturnAnchorResult.Invalidated
    } catch (_: AgentNotFound) {
        SubagentReturnAnchorResult.Invalidated
    } catch (failure: Throwable) {
        // Native kRPC can carry an untyped remote failure as a bare Throwable.
        if (failure is Error) throw failure
        if (!isCurrent()) SubagentReturnAnchorResult.Invalidated else SubagentReturnAnchorResult.ReadFailed(failure)
    }
}

internal fun KodexAgentStorage.observeSubagentCompletionAnchor(
    head: StateFlow<TimelineHead>, childAgentId: AgentId, isBound: () -> Boolean,
): Flow<Boolean> = flow {
    var observedClock: RevertClock? = null
    var checkedThrough = -1
    var found = false
    head.collect { (clock, latest) ->
        if (clock != observedClock) {
            observedClock = clock
            checkedThrough = -1
            found = false
            emit(false)
        }
        if (!found && latest > checkedThrough) {
            when (val result = findSubagentReturnAnchor(
                this@observeSubagentCompletionAnchor, head, childAgentId, AgentCommitType.EventSubagentCompleted,
                range = (checkedThrough + 1)..latest,
                isBound = { head.value.revertClock == clock && isBound() },
            )) {
                is SubagentReturnAnchorResult.Found -> {
                    found = result.revertClock == head.value.revertClock && isBound()
                    emit(found)
                }
                SubagentReturnAnchorResult.Missing -> checkedThrough = latest
                else -> Unit
            }
        }
    }
}.distinctUntilChanged()

private const val AnchorPageSize = 64
