package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow

internal fun List<AgentCommit>.hasUnreplayableRecord(
    allowOpaquePrivateHistory: Boolean = false,
): Boolean = any { commit ->
    when (commit) {
        is UnknownWork -> true
        is CompactionPoint.Native -> !allowOpaquePrivateHistory || commit.encryptedContent.isBlank()
        is StableReasoning -> {
            val encrypted = commit.item.encryptedContent
            !encrypted.isNullOrEmpty() && (!allowOpaquePrivateHistory || encrypted.isBlank())
        }
        is CompactionPoint.Repaired ->
            commit.expandWindow().ambiguous || commit.items.hasUnreplayableRecord(allowOpaquePrivateHistory)
        is CompactionPoint.Pruned ->
            commit.expandWindow().ambiguous || commit.items.hasUnreplayableRecord(allowOpaquePrivateHistory)
        else -> false
    }
}

internal fun List<AgentCommit>.containsNativeCompaction(): Boolean = any { commit ->
    when (commit) {
        is CompactionPoint.Native -> true
        is CompactionPoint.Repaired -> commit.items.containsNativeCompaction()
        is CompactionPoint.Pruned -> commit.items.containsNativeCompaction()
        else -> false
    }
}
