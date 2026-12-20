package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume

public fun revertExecutionDecision(
    resume: Boolean,
    retainedState: CommitType?,
    retainedSettings: Boolean,
    hasReplayableHistory: Boolean,
    hasPending: Boolean,
): AgentLifecycleCommit? = when {
    resume -> {
        if (!retainedSettings || !hasReplayableHistory) throw RevertContinuationUnavailableException()
        Resume()
    }
    hasPending -> Completed.Success
    retainedState == null || retainedState == CommitType.CompletedFailure || retainedState == CommitType.CompletedSuccess ||
        retainedState == CommitType.AssistantMessageFinal || retainedState == CommitType.CompactionPoint -> null
    else -> Completed.Success
}

public class RevertContinuationUnavailableException :
    IllegalArgumentException("Cannot resume after reverting to a position without replayable context.")
