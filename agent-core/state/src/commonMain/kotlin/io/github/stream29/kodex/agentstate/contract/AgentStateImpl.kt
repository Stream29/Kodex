package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock

private val manualCompactionConversationTypes: Set<CommitType> =
    CommitType.StateHistoryCommitTypes.filterNot { type ->
        type.isLifecycleDecision || type == CommitType.CompactionPoint
    }.toSet()

public actual fun CommitType.atSafePoint(): CommitType = when (this) {
    CommitType.AssistantMessageFinal, CommitType.CompactionPoint -> CommitType.CompletedSuccess
    else -> this
}

public actual suspend fun KodexAgentStorage.canManuallyCompact(
    position: AgentStateAndPending,
    revertClock: RevertClock,
): Boolean {
    if (!position.state.allowsCompactionPhase) return false
    val selected = position.stateCommit ?: return false
    if (!selected.commit.commitType.isLifecycleDecision) return true
    val upper = selected.commitIndex
    if (readCommitGroupPage(
            range = 1L..upper,
            types = manualCompactionConversationTypes,
            limit = 0,
            direction = CommitGroupPageDirection.Last,
            expectedRevertClock = revertClock,
        ).hasMore
    ) {
        return true
    }
    return findLatestNonTransparentGroupCommitAt(
        revertClock = revertClock,
        commitIndex = upper,
        types = setOf(CommitType.CompactionPoint),
    ) { group -> group.firstOrNull() } != null
}
