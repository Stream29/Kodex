package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException

private val manualCompactionConversationTypes: Set<CommitType> =
    CommitType.StateHistoryCommitTypes.filterNot { type ->
        type.isLifecycleDecision || type == CommitType.CompactionPoint
    }.toSet()

public actual fun CommitType.atSafePoint(): CommitType = when (this) {
    CommitType.AssistantMessageFinal, CommitType.CompactionPoint -> CommitType.CompletedSuccess
    else -> this
}

public actual fun AgentState.canPark(controlsEmpty: Boolean): Boolean =
    controlsEmpty && canPark

public actual fun AgentState.resumesAfter(resume: Boolean?): Boolean =
    resume ?: canRequestLlm

public actual fun AgentState.canResume(reason: ResumeReason?): Boolean = when {
    canRequestLlm || this is AgentState.ToolPending -> true
    this is AgentState.Completed -> reason == ResumeReason.UserRequest || reason == ResumeReason.Handoff
    else -> false
}

public actual fun mergeResumeReason(current: ResumeReason?, incoming: ResumeReason): ResumeReason = when {
    current == ResumeReason.Handoff || incoming == ResumeReason.Handoff -> ResumeReason.Handoff
    current == ResumeReason.UserRequest || incoming == ResumeReason.UserRequest -> ResumeReason.UserRequest
    current == ResumeReason.Recovery || incoming == ResumeReason.Recovery -> ResumeReason.Recovery
    else -> incoming
}

public actual fun AgentState.manualCompactionHandling(): ManualCompactionHandling = when (this) {
    AgentState.Empty -> ManualCompactionHandling.UnchangedEmpty
    is AgentState.ToolPending, is AgentState.AwaitPending -> ManualCompactionHandling.InterruptPendingAndCompact
    AgentState.UserMessage,
    AgentState.AssistantCommentary,
    AgentState.ToolCompleted,
    AgentState.Resuming,
    AgentState.Completed.Success,
    is AgentState.Completed.Failure,
    -> ManualCompactionHandling.Direct
}

public actual suspend fun KodexAgentStorage.canManuallyCompact(
    position: AgentStateAndPending,
    revertClock: RevertClock,
): Boolean = canManuallyCompact(position, revertClock, allowInterruptAndUnchanged = false)

public actual suspend fun KodexAgentStorage.canManuallyCompact(
    position: AgentStateAndPending,
    revertClock: RevertClock,
    allowInterruptAndUnchanged: Boolean,
): Boolean {
    if (allowInterruptAndUnchanged) {
        val head = currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        return true
    }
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
