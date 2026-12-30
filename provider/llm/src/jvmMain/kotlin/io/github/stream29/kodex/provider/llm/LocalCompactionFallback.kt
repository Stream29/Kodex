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
internal class LocalCompactionFallback(
    private val budget: AutoMaintenanceBudget? = null,
) {
    var usingHistoryHandoff: Boolean = budget?.usingHistoryHandoff ?: false
        private set
    var handoffWrites: Int = budget?.handoffWrites ?: 0
        private set

    suspend fun historyHandoff(write: suspend () -> Long?): Long? {
        usingHistoryHandoff = true
        primaryCompactionAttempted = true
        budget?.usingHistoryHandoff = true
        budget?.primaryCompactionAttempted = true
        val index = write() ?: return null
        handoffWrites++
        budget?.handoffWrites = handoffWrites
        budget?.lastHandoffIndex = index
        return index
    }
    private var primaryCompactionAttempted: Boolean = budget?.primaryCompactionAttempted ?: false
    private var stage: LocalCompactionFallbackStage = LocalCompactionFallbackStage.None

    suspend fun tryPreCompaction(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        primaryCompact: suspend () -> Long?,
        onPrimaryFailure: (Exception) -> Unit,
        onUnavailable: suspend () -> Boolean = { false },
    ): Boolean {
        if (primaryCompactionAttempted) return onUnavailable()
        primaryCompactionAttempted = true
        budget?.primaryCompactionAttempted = true
        val committed = try {
            primaryCompact()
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
                if (committedCompaction) return true
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            } else if (actual != frontier) {
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            } else {
                onPrimaryFailure(failure)
                return onUnavailable()
            }
        }
        return committed != null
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
}
