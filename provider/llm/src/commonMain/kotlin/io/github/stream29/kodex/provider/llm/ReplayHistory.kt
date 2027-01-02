package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork

internal fun List<AgentCommit>.hasUnreplayableRecord(
    allowOpaquePrivateHistory: Boolean = false,
): Boolean = any { commit ->
    when (commit) {
        is UnknownWork -> true
        is CompactionPoint -> {
            val native = commit.artifact as? CompactionPoint.Native
            (native != null && (!allowOpaquePrivateHistory || native.encryptedContent.isBlank())) ||
                commit.active.hasUnreplayableRecord(allowOpaquePrivateHistory)
        }
        is StableReasoning -> {
            val encrypted = commit.item.encryptedContent
            !encrypted.isNullOrEmpty() && (!allowOpaquePrivateHistory || encrypted.isBlank())
        }
        else -> false
    }
}

internal fun List<AgentCommit>.containsNativeCompaction(): Boolean = any { commit ->
    commit is CompactionPoint && commit.artifact is CompactionPoint.Native
}
