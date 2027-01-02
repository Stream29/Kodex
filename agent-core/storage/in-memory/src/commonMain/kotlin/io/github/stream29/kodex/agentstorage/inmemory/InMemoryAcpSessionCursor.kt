package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchLlmInvalidationReason
import io.github.stream29.kodex.agentstorage.contract.AcpCursorChange
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskBatchEffect
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskFenceMismatchException
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.applyAcpNativeAskBatchEffect
import io.github.stream29.kodex.agentstorage.contract.isPendingAcpNative
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode

/**
 * Private per-agent in-memory slot for ACP session cursor K and the open turn's native-ask call
 * fence (§7). Never serialized into commit history, never copied on fork, and strictly mutated
 * under the owning timeline mutex.
 */
internal class InMemoryAcpSessionCursor {
    var current: AcpSessionCursor? = null
        private set

    var activeAskFence: AcpNativeAskDispatchFence? = null
        private set

    fun requireMatches(
        expected: AcpSessionCursor?,
        boundary: ExecutionBoundary,
        actualFrontier: MainTrackFrontier,
    ) {
        if (current != expected) {
            throw MainTrackFrontierMismatchException(
                expectedTurnClock = boundary.frontier.turnClock,
                expectedMainTrackIndex = boundary.frontier.mainTrackIndex,
                actual = actualFrontier,
            )
        }
    }

    fun requireTakeable(
        cursor: AcpSessionCursor,
        expected: ExecutionBoundary,
        actualFrontier: MainTrackFrontier,
        obligations: AcpQuestionObligations,
    ) {
        requireMatches(cursor, expected, actualFrontier)
        if (!obligations.clear) {
            throw AcpNativeAskFenceMismatchException(
                "Cannot take ACP cursor for '${cursor.externalSessionId}': " +
                    "unanswered=${obligations.unanswered.size}, undelivered=${obligations.undelivered.size}.",
            )
        }
    }

    fun validateReplacement(replacement: AcpSessionCursor?, maxHead: HistoryPosition) {
        if (replacement != null) {
            require(replacement.through <= maxHead) {
                "AcpSessionCursor.through (${replacement.through}) exceeds committed head ($maxHead)."
            }
        }
    }

    fun applyChange(change: AcpCursorChange) {
        current = change.replacement
        activeAskFence = null
    }

    fun clearOnTake() {
        current = null
    }

    fun clearAll() {
        current = null
        activeAskFence = null
    }

    fun onTurnSealed() {
        activeAskFence = null
    }

    fun requireCanCreateNativeAsk(fence: AcpNativeAskDispatchFence) {
        if (current != null) {
            throw AcpNativeAskFenceMismatchException(
                "ACP native ask requires empty K for session '${fence.externalSessionId}'.",
            )
        }
        val bound = activeAskFence
        if (bound != null && bound != fence) {
            throw AcpNativeAskFenceMismatchException(
                "ACP native ask call identity '${fence.callId}' does not match active call '${bound.callId}'.",
            )
        }
    }

    fun bindActiveAskFence(fence: AcpNativeAskDispatchFence) {
        activeAskFence = fence
    }

    fun canWithdrawNativeAsks(fence: AcpNativeAskDispatchFence): Boolean =
        current == null && (activeAskFence == null || activeAskFence == fence)

    fun clearActiveAskFenceIfMatches(fence: AcpNativeAskDispatchFence) {
        if (activeAskFence == fence) activeAskFence = null
    }
}

internal fun resolveAcpQuestionObligations(
    owner: AgentId?,
    expected: ExecutionBoundary,
    cursor: AcpSessionCursor,
    askEntries: List<AskUserEntry>,
    hasSourceThroughHead: (String, HistoryPosition) -> Boolean,
): AcpQuestionObligations {
    val head = expected.head ?: return AcpQuestionObligations(null, emptySet(), emptySet())
    if (askEntries.isEmpty()) return AcpQuestionObligations(head, emptySet(), emptySet())
    val revertClock = expected.frontier.revertClock
    val unanswered = LinkedHashSet<AskId>()
    val undelivered = LinkedHashSet<AskId>()
    for (ask in askEntries) {
        val source = ask.source as? AskUserSource.AcpNative ?: continue
        if (ask.deliveryMode != AskUserDeliveryMode.SteerTurn || source.externalSessionId != cursor.externalSessionId) {
            continue
        }
        val answer = ask.answer
        if (answer == null) {
            unanswered += ask.askId
        } else if (answer.resolvedRevertClock == revertClock) {
            if (owner == null) {
                undelivered += ask.askId
            } else {
                val bare = DynamicEventId.Resolved(owner, revertClock, ask.askId).encode()
                val delivery = dynamicEventDeliveryCommandId(bare, owner)
                if (!hasSourceThroughHead(delivery, head) && !hasSourceThroughHead(bare, head)) {
                    undelivered += ask.askId
                }
            }
        }
    }
    return AcpQuestionObligations(head, unanswered, undelivered)
}

internal fun withdrawAllPendingAcpNativeAsks(entries: List<AskUserEntry>): List<AskUserEntry>? =
    entries.filterNot { it.isPendingAcpNative() }.takeIf { it.size != entries.size }

internal data class LegacyAcpBatchResolution(
    val commits: List<AgentCommit>,
    val clearCursor: Boolean,
)

/** Applies private-K native-ask withdrawal/unbinding for legacy write paths without scanning history C. */
internal fun resolveLegacyAcpBatchEffects(
    cursor: AcpSessionCursor?,
    commits: List<AgentCommit>,
    latestEntries: List<AskUserEntry>,
): LegacyAcpBatchResolution {
    if (commits.any { it is IndexEvent.Steer.TurnAborted }) {
        return LegacyAcpBatchResolution(appendWithdrawAllPendingNativeAsks(commits, latestEntries), clearCursor = true)
    }
    val invalidation = commits.filterIsInstance<Continuation.Invalid>().lastOrNull()
    if (invalidation != null) {
        if (cursor != null) {
            val effect = if (invalidation.reason == SwitchLlmInvalidationReason) {
                AcpNativeAskBatchEffect.Unbind(cursor.externalSessionId)
            } else {
                AcpNativeAskBatchEffect.Withdraw(cursor.externalSessionId)
            }
            return LegacyAcpBatchResolution(
                commits = applyAcpNativeAskBatchEffect(commits, effect, latestEntries),
                clearCursor = true,
            )
        }
        val adjusted = if (invalidation.reason == SwitchLlmInvalidationReason) {
            commits
        } else {
            appendWithdrawAllPendingNativeAsks(commits, latestEntries)
        }
        return LegacyAcpBatchResolution(adjusted, clearCursor = true)
    }
    if (cursor == null && commits.any { it is Completed.Failure }) {
        return LegacyAcpBatchResolution(appendWithdrawAllPendingNativeAsks(commits, latestEntries), clearCursor = false)
    }
    return LegacyAcpBatchResolution(commits, clearCursor = false)
}

private fun appendWithdrawAllPendingNativeAsks(
    commits: List<AgentCommit>,
    latestEntries: List<AskUserEntry>,
): List<AgentCommit> {
    val index = commits.indexOfFirst { it is AskUserSnapshot }
    val entries = if (index < 0) latestEntries else (commits[index] as AskUserSnapshot).entries
    val changed = withdrawAllPendingAcpNativeAsks(entries) ?: return commits
    val snapshot = AskUserSnapshot(changed)
    return if (index < 0) commits + snapshot else commits.toMutableList().apply { set(index, snapshot) }
}
