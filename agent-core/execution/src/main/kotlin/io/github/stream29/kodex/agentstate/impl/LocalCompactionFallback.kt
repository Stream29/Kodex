package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstate.contract.pruneWindowWithHandoff
import io.github.stream29.kodex.agentstate.contract.pureHandoffCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.agentstorage.contract.ext.essentialHandoffRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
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
 * Request-scoped two-stage local compaction fallback state machine shared by Responses and Gemini
 * providers, with lost-receipt frontier verification after primary compaction failures.
 */
internal class LocalCompactionFallback(
    private val writeRecovery: (suspend (LocalCompactionFallbackStage) -> Boolean)? = null,
) {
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
        host: ProviderHost,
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
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        canAutoCompact: Boolean,
        primaryCompact: suspend () -> Long,
        onPrimaryFailure: (Exception) -> Unit,
        canReplayPruned: (CompactionPoint.Pruned) -> Boolean = { true },
        trailingCommits: List<AgentCommit> = listOf(Resume()),
        onRetainedItemsFailure: (Exception) -> Unit,
        afterCommit: suspend () -> Unit = {},
    ): Boolean {
        val shouldTryPrimary = canAutoCompact &&
            !primaryCompactionAttempted &&
            stage == LocalCompactionFallbackStage.None
        primaryCompactionAttempted = true
        if (shouldTryPrimary && tryPrimaryCompaction(
                host = host,
                frontier = frontier,
                primaryCompact = primaryCompact,
                onPrimaryFailure = onPrimaryFailure,
                afterCommit = afterCommit,
            )
        ) {
            return true
        }
        if (usingHistoryHandoff) return false
        return commitLocalFallback(
            host = host,
            frontier = frontier,
            settings = settings,
            targetHead = null,
            canReplayPruned = canReplayPruned,
            trailingCommits = trailingCommits,
            retryOnProgressDrift = true,
            onRetainedItemsFailure = onRetainedItemsFailure,
            afterCommit = afterCommit,
        )
    }

    suspend fun commitLocalFallback(
        host: ProviderHost,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        targetHead: Long? = null,
        canReplayPruned: (CompactionPoint.Pruned) -> Boolean = { true },
        trailingCommits: List<AgentCommit> = listOf(Resume()),
        retryOnProgressDrift: Boolean = true,
        onRetainedItemsFailure: (Exception) -> Unit,
        afterCommit: suspend () -> Unit = {},
    ): Boolean {
        if (stage == LocalCompactionFallbackStage.PureHandoff) return false
        host.requireActiveTurn()
        writeRecovery?.let { write ->
            if (stage == LocalCompactionFallbackStage.None && write(LocalCompactionFallbackStage.PrunedWithHandoff)) {
                stage = LocalCompactionFallbackStage.PrunedWithHandoff
            } else {
                if (!write(LocalCompactionFallbackStage.PureHandoff)) return false
                stage = LocalCompactionFallbackStage.PureHandoff
            }
            afterCommit()
            return true
        }
        val storage = host.storage
        val fallbackHead = targetHead ?: storage.contentHeadAt(frontier)
        val through = storage.getLastCommitsIn(
            fallbackHead..fallbackHead,
            limit = 1,
            expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.position ?: return false
        val window = storage.modelWindowAt(fallbackHead, frontier.revertClock).map { it.commit }
        val pruned = if (stage == LocalCompactionFallbackStage.None) {
            pruneWindowWithHandoff(window, through)?.takeIf(canReplayPruned)
        } else {
            null
        }
        val nextStage: LocalCompactionFallbackStage
        val checkpoint: CompactionPoint = if (pruned != null) {
            nextStage = LocalCompactionFallbackStage.PrunedWithHandoff
            pruned
        } else {
            nextStage = LocalCompactionFallbackStage.PureHandoff
            val retained = try {
                storage.buildCompactionRetainedItems(fallbackHead, frontier.revertClock)
                    .essentialHandoffRetainedItems()
            } catch (failure: Exception) {
                if (failure.isNonSwallowableCompactionControlFailure()) throw failure
                onRetainedItemsFailure(failure)
                emptyList()
            }
            pureHandoffCheckpoint(through, retained)
        }
        val batch = listOf(checkpoint, settings.nextContextWindow()) + trailingCommits
        if (checkpoint is CompactionPoint.Handoff && retryOnProgressDrift) {
            storage.commitRetainedView(batch, fallbackHead, frontier.revertClock) { commits, head ->
                host.commit(frontier, commits, replayThrough = head)
            }
        } else {
            host.commit(frontier, batch, replayThrough = fallbackHead)
        }
        stage = nextStage
        afterCommit()
        return true
    }

    private suspend fun tryPrimaryCompaction(
        host: ProviderHost,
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
                host.storage.getCommitsIn(
                    (frontier.mainTrackIndex + 1)..actual.mainTrackIndex,
                    setOf(CommitType.CompactionPoint),
                    frontier.revertClock,
                ).isNotEmpty()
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
