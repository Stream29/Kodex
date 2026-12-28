package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import kotlinx.coroutines.CancellationException

internal enum class LocalCompactionFallbackStage {
    None,
    PrunedWithHandoff,
    PureHandoff,
}

internal fun Throwable.isNonSwallowableCompactionControlFailure(): Boolean =
    this is CancellationException ||
        this is ProviderUnavailableException ||
        isProviderWriteOwnershipLost() ||
        this is MainTrackFrontierMismatchException ||
        this is RevertClockMismatchException ||
        this is TurnInvalidException ||
        this is TurnCancellingException ||
        this is TurnStoreException ||
        this is TurnErrorAlreadyCommittedException

internal suspend fun KodexAgentStorage.contentHeadAt(frontier: MainTrackFrontier): Long {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

/**
 * Responses and Gemini share one primary attempt per request and verify lost receipts.
 * Responses handles history handoff separately; only Gemini uses staged forced recovery.
 */
internal class LocalCompactionFallback {
    var usingHistoryHandoff: Boolean = false
        private set
    var handoffWrites: Int = 0
        private set

    suspend fun historyHandoff(write: suspend () -> Long?): Long? {
        usingHistoryHandoff = true
        primaryCompactionAttempted = true
        val index = write() ?: return null
        handoffWrites++
        return index
    }
    private var primaryCompactionAttempted: Boolean = false
    private var stage: LocalCompactionFallbackStage = LocalCompactionFallbackStage.None

    suspend fun tryPreCompaction(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        primaryCompact: suspend () -> Long,
        onPrimaryFailure: (Exception) -> Unit,
        afterCommit: suspend () -> Unit = {},
    ): Boolean {
        if (primaryCompactionAttempted) return false
        primaryCompactionAttempted = true
        return tryPrimaryCompaction(
            host = host,
            frontier = frontier,
            primaryCompact = primaryCompact,
            onPrimaryFailure = onPrimaryFailure,
            afterCommit = afterCommit,
        )
    }

    suspend fun recoverForced(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        primaryCompact: suspend () -> Long,
        onPrimaryFailure: (Exception) -> Unit,
        writeRecovery: suspend (LocalCompactionFallbackStage) -> Boolean,
    ): Boolean {
        if (tryPreCompaction(host, frontier, primaryCompact, onPrimaryFailure)) return true
        if (usingHistoryHandoff || stage == LocalCompactionFallbackStage.PureHandoff) return false
        host.requireActiveTurn()
        if (stage == LocalCompactionFallbackStage.None && writeRecovery(LocalCompactionFallbackStage.PrunedWithHandoff)) {
            stage = LocalCompactionFallbackStage.PrunedWithHandoff
        } else {
            if (!writeRecovery(LocalCompactionFallbackStage.PureHandoff)) return false
            stage = LocalCompactionFallbackStage.PureHandoff
        }
        return true
    }

    private suspend fun tryPrimaryCompaction(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        primaryCompact: suspend () -> Long,
        onPrimaryFailure: (Exception) -> Unit,
        afterCommit: suspend () -> Unit,
    ): Boolean = try {
        primaryCompact()
        afterCommit()
        true
    } catch (failure: Exception) {
        if (usingHistoryHandoff || failure.isNonSwallowableCompactionControlFailure()) throw failure
        val actual = try {
            host.currentFrontier()
        } catch (readFailure: Exception) {
            if (readFailure.isNonSwallowableCompactionControlFailure()) throw readFailure
            failure.addSuppressed(readFailure)
            throw failure
        }
        if (actual.revertClock != frontier.revertClock) {
            throw RevertClockMismatchException(frontier.revertClock, actual.revertClock)
        }
        if (actual.turnClock != frontier.turnClock) {
            throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
        }
        if (actual.mainTrackIndex > frontier.mainTrackIndex) {
            val committedCompaction = try {
                val head = TimelineHead(frontier.revertClock, actual.mainTrackIndex)
                val latest = host.storage.modelWindowAt(head, emptySet()).checkpoint
                latest != null && latest.commitIndex > frontier.mainTrackIndex
            } catch (readFailure: Exception) {
                if (readFailure.isNonSwallowableCompactionControlFailure()) throw readFailure
                failure.addSuppressed(readFailure)
                throw failure
            }
            if (committedCompaction) {
                afterCommit()
                true
            } else {
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            }
        } else if (actual != frontier) {
            throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
        } else {
            onPrimaryFailure(failure)
            false
        }
    }
}
