package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.provider.llm.acp.acpContinuationAt
import io.github.stream29.kodex.provider.llm.acp.activeAcpContinuationWithIndex

public actual suspend fun KodexAgentStorage.continuationAt(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    stateCommit: IndexedAgentCommit?,
): ContinuationDecision {
    if (settings.runner !is AgentRunnerSettings.Acp) return ContinuationDecision(stateCommit?.commit as? Resume)
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return acpContinuationAt(frontier, head.headIndex, settings, stateCommit)
}

public actual suspend fun KodexAgentStorage.hasActiveAcpContinuation(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
    externalSessionId: String,
): Boolean = activeAcpContinuationWithIndex(settings, frontier)?.cursor?.externalSessionId == externalSessionId

public actual suspend fun KodexAgentStorage.interruptedContinuation(frontier: MainTrackFrontier): Continuation.Invalid? {
    if (frontier.mainTrackIndex == 0L) return null
    val settings = getLastCommitsIn(
        1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock,
    ).singleOrNull()?.commit as? KodexAgentSettings ?: return null
    activeAcpContinuationWithIndex(settings, frontier) ?: return null
    return Continuation.Invalid(CancelUnfencedInvalidationReason, frontier.mainTrackIndex)
}

public actual fun PendingRecord.settleInterrupted(message: String): AgentCommit? = toFailedCommitOrNull(message)
