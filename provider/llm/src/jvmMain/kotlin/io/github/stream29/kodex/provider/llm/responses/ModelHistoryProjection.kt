package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateHistoryItemsTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toCompactionRetainedResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.encodeResponsesTools
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure

/**
 * Projects the semantic state track into Responses history. Continuation, pending
 * records and observations are not model input.
 *
 * - Projects historical [CompactionRetainedItem] leaves separately from active commits.
 * - Filters `StableReasoning` items that lack valid encrypted content (e.g., ACP thought blocks).
 * - Projects `StableAcpToolCall` as readable title + summary text only (no raw protocol payloads).
 */
internal class ModelHistoryProjection(
    private val agentId: AgentId? = null,
    private val revertClock: Long = 0L,
) {
    fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for (commit in commits) appendCommit(commit)
    }

    fun project(
        history: List<CompactionRetainedItem>,
        artifact: CompactionPoint?,
        active: List<AgentCommit>,
    ): List<ResponseItem.HistoryItem> {
        require(artifact == null || (artifact !is CompactionPoint.Pruned && artifact !is CompactionPoint.Repaired)) {
            "Checkpoint artifact must already be expanded."
        }
        require(artifact == null || artifact.retainedItems.isEmpty()) {
            "Checkpoint artifact must not carry retainedItems separately from history."
        }
        require(active.none { it is CompactionPoint }) {
            "Active suffix cannot contain checkpoints."
        }
        return buildList {
            appendExpanded(history, artifact, active)
        }
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendExpanded(
        history: List<CompactionRetainedItem>,
        artifact: CompactionPoint?,
        active: List<AgentCommit>,
    ) {
        for (item in history) addAll(item.toCompactionRetainedResponseHistoryItems())
        if (artifact != null) appendArtifact(artifact)
        for (item in active) appendCommit(item)
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendArtifact(artifact: CompactionPoint) {
        when (artifact) {
            is CompactionPoint.Native ->
                add(ResponseItem.Compaction(id = artifact.id, encryptedContent = artifact.encryptedContent))
            is CompactionPoint.Handoff -> {
                val resolvedAgentId = agentId
                    ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
                addAll(artifact.copy(retainedItems = emptyList(), windowState = null).toResponseHistoryItems(resolvedAgentId, revertClock))
            }
            is CompactionPoint.Summary ->
                addAll(artifact.copy(retainedItems = emptyList(), windowState = null).toResponseHistoryItems())
            is CompactionPoint.Pruned, is CompactionPoint.Repaired ->
                error("Unexpected unexpanded container")
        }
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendCommit(commit: AgentCommit) {
        if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) return
        when (commit) {
            is CompactionPoint -> {
                val window = commit.expandWindow()
                if (window.ambiguous) {
                    throw ReplayProjectionFailure(0, "Ambiguous legacy checkpoint boundaries.")
                }
                appendExpanded(window.history, window.artifact, window.active)
            }
            is StableReasoning -> {
                // Filter out reasoning items without encrypted content (e.g., ACP thoughts or cross-provider reasoning).
                if (!commit.item.encryptedContent.isNullOrBlank()) {
                    add(commit.item)
                }
            }
            else -> addAll(if (agentId == null) commit.toResponseHistoryItems() else commit.toResponseHistoryItems(agentId, revertClock))
        }
    }
}

/**
 * Estimates the visible model input from the same prefix, history, instructions and tools
 * as the ordinary request. Opaque ciphertext and image URLs are transport bytes, not text
 * tokens; their decoded provider-side costs aren't known locally.
 */
internal fun estimateResponsesInputTokens(
    input: List<ResponseItem.HistoryItem>,
    instructions: String,
    tools: List<ToolSpec>,
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
): Long = estimateHistoryItemsTokens(input, instructions, encodeResponsesTools(protocol, tools))

internal fun List<AgentCommit>.withoutHandoffs(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is CompactionPoint.Handoff -> commit.retainedItems.takeIf { it.isNotEmpty() }
            ?.let { CompactionPoint.Summary("", it) }
        is CompactionPoint.Repaired -> {
            val filtered = commit.items.withoutHandoffs()
            if (filtered == commit.items) commit else CompactionPoint.Repaired(filtered)
        }
        is CompactionPoint.Pruned -> {
            val filtered = commit.items.withoutHandoffs()
            if (filtered == commit.items) commit else CompactionPoint.Pruned(filtered)
        }
        else -> commit
    }
}

internal fun List<AgentCommit>.containsEncryptedReasoning(): Boolean = any { commit ->
    when (commit) {
        is StableReasoning -> !commit.item.encryptedContent.isNullOrBlank()
        is CompactionPoint.Repaired -> commit.items.containsEncryptedReasoning()
        is CompactionPoint.Pruned -> commit.items.containsEncryptedReasoning()
        else -> false
    }
}
