package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.ChildMatch
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

private sealed interface CompletionProbeResult {
    data object Found : CompletionProbeResult
    data object Missing : CompletionProbeResult
    data object Invalidated : CompletionProbeResult
    data class ReadFailed(val cause: Throwable) : CompletionProbeResult
}

/**
 * Probes `(checkedThrough, position.headIndex]` for [ChildKind.Completion] within one binding and
 * clock. Only retryable `projection.read` failures retry the same page; every continuation belongs
 * to the same parent, clock and upper boundary.
 */
private suspend fun probeCompletion(
    projection: HistoryProjectionPort,
    childAgentId: AgentId,
    position: TimelineHead,
    checkedThrough: Long,
    recoveryEpoch: StateFlow<Long>,
    isBound: () -> Boolean,
): CompletionProbeResult {
    suspend fun current(): Boolean {
        currentCoroutineContext().ensureActive()
        return isBound() && projection.currentHead().revertClock == position.revertClock
    }

    var before: Row? = null
    val backoff = SessionRecoveryBackoff(initial = 1.seconds) { Random.nextDouble(0.8, 1.2) }
    var loggedTransientForPage = false
    while (true) {
        if (!current()) return CompletionProbeResult.Invalidated
        val epochBeforeRead = recoveryEpoch.value
        val result = try {
            projection.read(
                AgentHistoryQuery.ChildEvent(position, childAgentId, ChildKind.Completion, checkedThrough, before),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is Error) throw failure
            if (!current() || failure.isProbeInvalidation()) return CompletionProbeResult.Invalidated
            if (failure.isRetryableRpcRead()) {
                if (!loggedTransientForPage) {
                    loggedTransientForPage = true
                    completionProbeLogger.warn(failure) {
                        "Completion probe transiently failed for parent #${projection.agentId.value}, " +
                            "child #${childAgentId.value}, clock=${position.revertClock.value}, " +
                            "head=${position.headIndex}, after=$checkedThrough, before=$before; retrying. " +
                            failure.frontendDiagnostic()
                    }
                }
                withTimeoutOrNull(backoff.next()) {
                    recoveryEpoch.first { it != epochBeforeRead }
                }
                continue
            }
            if (!failure.isGloballyHandledProbeError()) {
                completionProbeLogger.warn(failure) {
                    "Completion probe failed for parent #${projection.agentId.value}, " +
                        "child #${childAgentId.value}, clock=${position.revertClock.value}, " +
                        "head=${position.headIndex}, after=$checkedThrough, before=$before. " +
                        failure.frontendDiagnostic()
                }
            }
            return CompletionProbeResult.ReadFailed(failure)
        }
        if (!current()) return CompletionProbeResult.Invalidated
        try {
            val typed = result as AgentHistoryResult.ChildEvent
            check(typed.head == position) { "Child event returned a different history boundary." }
            val last = before?.commitIndex?.minus(1) ?: position.headIndex
            when (val match = typed.match) {
                is ChildMatch.Matched -> return CompletionProbeResult.Found
                is ChildMatch.ScanBudgetReached -> {
                    check(
                        match.resumeCursor > checkedThrough &&
                            match.resumeCursor <= last &&
                            typed.checkedThrough == checkedThrough,
                    ) { "Invalid child event continuation." }
                    before = Row(match.resumeCursor, 0)
                    backoff.reset()
                    loggedTransientForPage = false
                }
                ChildMatch.NotFound -> {
                    check(typed.checkedThrough == last) { "Incomplete child event prefix." }
                    // Exhausting the prefix also closes every already checked suffix.
                    return CompletionProbeResult.Missing
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is Error) throw failure
            if (!current()) return CompletionProbeResult.Invalidated
            completionProbeLogger.warn(failure) {
                "Completion probe response validation failed for parent #${projection.agentId.value}, " +
                    "child #${childAgentId.value}, clock=${position.revertClock.value}, " +
                    "head=${position.headIndex}, after=$checkedThrough, before=$before. " +
                    failure.frontendDiagnostic()
            }
            return CompletionProbeResult.ReadFailed(failure)
        }
    }
}

internal fun HistoryProjectionPort.observeSubagentCompletionAnchor(
    childAgentId: AgentId,
    targetClock: RevertClock,
    recoveryEpoch: StateFlow<Long>,
    isBound: () -> Boolean,
): Flow<Boolean> = flow {
    var checkedThrough = 0L
    emit(false)
    head.transformWhile<TimelineHead, Boolean> { position ->
        if (!isBound() || position.revertClock != targetClock) return@transformWhile false
        if (position.headIndex <= checkedThrough) return@transformWhile true
        when (probeCompletion(
            this@observeSubagentCompletionAnchor,
            childAgentId,
            position,
            checkedThrough,
            recoveryEpoch,
            isBound,
        )) {
            CompletionProbeResult.Found -> {
                if (isBound() && currentHead().revertClock == targetClock) emit(true)
                false
            }
            CompletionProbeResult.Missing -> {
                checkedThrough = position.headIndex
                true
            }
            CompletionProbeResult.Invalidated, is CompletionProbeResult.ReadFailed -> false
        }
    }.collect { emit(it) }
}.distinctUntilChanged()

private fun Throwable.isProbeInvalidation(): Boolean = when (this) {
    is RevertClockMismatchException, is AgentNotFound, is SessionNotFound -> true
    else -> hasBusinessErrorCode(BusinessErrorCode.REVERT_CLOCK_MISMATCH) ||
        hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_FOUND) ||
        hasBusinessErrorCode(BusinessErrorCode.SESSION_NOT_FOUND)
}

private fun Throwable.isGloballyHandledProbeError(): Boolean =
    hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) ||
        hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)

private val completionProbeLogger = KotlinLogging.logger {}
