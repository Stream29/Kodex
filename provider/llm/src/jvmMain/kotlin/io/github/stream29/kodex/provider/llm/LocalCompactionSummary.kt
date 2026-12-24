package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.provider.llm.responses.ModelHistoryProjection

/** Reads the active model window for deterministic handoff projection. */
internal suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Long,
): List<AgentCommit> {
    if (atIndex <= 0L) return emptyList()
    return readPlaintextCommitsForHandoff(storage, atIndex, storage.currentHead().revertClock)
}

internal suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Long,
    expectedRevertClock: RevertClock,
): List<AgentCommit> {
    if (atIndex <= 0L) return emptyList()
    return storage.modelWindowAt(atIndex, expectedRevertClock).map { it.commit }
}

internal fun List<AgentCommit>.renderHandoffs(agentId: AgentId?, revertClock: Long): List<AgentCommit> = map { commit ->
    when (commit) {
        is CompactionPoint.Handoff -> {
            val resolvedAgentId = agentId
                ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
            CompactionPoint.Summary(
                commit.render(resolvedAgentId, revertClock),
                commit.retainedItems,
            )
        }
        is CompactionPoint.Repaired -> commit.copy(items = commit.items.renderHandoffs(agentId, revertClock))
        is CompactionPoint.Pruned -> commit.copy(items = commit.items.renderHandoffs(agentId, revertClock))
        else -> commit
    }
}

/** Projects plaintext history without encrypted reasoning or upstream-only compaction blobs. */
internal fun projectPlaintextHistoryForCompaction(
    commits: List<AgentCommit>,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): List<ResponseItem.HistoryItem> =
    ModelHistoryProjection(
        agentId = agentId,
        revertClock = revertClock,
        includeEncryptedReasoning = false,
        includeNativeCompaction = false,
    ).project(commits.withoutStructuredProgress())

/** The retention selector carries progress separately. */
internal fun List<AgentCommit>.withoutStructuredProgress(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is IndexEvent.NoSteer.ProgressNote -> null
        is CompactionPoint.Summary -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Native -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Handoff -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Pruned -> commit.copy(items = commit.items.withoutStructuredProgress())
        is CompactionPoint.Repaired -> commit.copy(items = commit.items.withoutStructuredProgress())
        else -> commit
    }
}

/** Deterministic plaintext recovery for Gemini. */
internal fun buildDeterministicPlaintextSummary(commits: List<AgentCommit>): String {
    if (commits.isEmpty()) return "Previous conversation history was compacted."
    val lines = mutableListOf<String>()
    for (commit in commits.filter {
        it is CompactionPoint.Summary || it is StableUserMessage || it is AssistantMessage ||
            it is StableAcpToolCall
    }.takeLast(40)) {
        when (commit) {
            is CompactionPoint.Summary -> {
                if (commit.summary.isNotBlank()) lines += "Prior summary:\n${commit.summary.take(1500)}"
            }
            is StableUserMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.InputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "User: ${text.take(600)}"
            }
            is AssistantMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.OutputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "Assistant: ${text.take(800)}"
            }
            is StableAcpToolCall -> {
                val detail = commit.summary?.take(200) ?: commit.status
                lines += "Tool [${commit.title}]: $detail"
            }
            else -> Unit
        }
    }
    return if (lines.isEmpty()) {
        "Previous conversation history was compacted."
    } else {
        lines.joinToString("\n\n").take(8_000)
    }
}
