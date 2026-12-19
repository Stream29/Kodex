package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType

public actual fun CommitType.atSafePoint(): CommitType = when (this) {
    CommitType.AssistantMessageFinal, CommitType.CompactionPoint -> CommitType.CompletedSuccess
    else -> this
}
