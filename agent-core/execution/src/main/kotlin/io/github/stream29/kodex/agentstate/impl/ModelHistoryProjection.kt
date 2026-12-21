package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.render
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toCompactionRetainedResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.encodeResponsesTools
import kotlinx.coroutines.CancellationException

/**
 * Projects the semantic state track into Responses history. Continuation, pending
 * records and observations are not model input.
 *
 * - Filters `StableReasoning` items that lack valid encrypted content (e.g., ACP thought blocks).
 * - Projects `StableAcpToolCall` as readable title + summary text only (no raw protocol payloads).
 */
internal class ModelHistoryProjection(
    private val agentId: AgentId? = null,
    private val revertClock: Long = 0L,
    private val includeEncryptedReasoning: Boolean = true,
    private val includeNativeCompaction: Boolean = true,
) {
    fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for (commit in commits) appendCommit(commit)
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendCommit(
        commit: AgentCommit,
        retained: Boolean = false,
    ) {
        if (retained && commit is CompactionRetainedItem) {
            addAll(commit.toCompactionRetainedResponseHistoryItems())
            return
        }
        if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) return
        when (commit) {
            is CompactionPoint.Native -> {
                for (item in commit.retainedItems) addAll(item.toCompactionRetainedResponseHistoryItems())
                if (includeNativeCompaction) {
                    add(ResponseItem.Compaction(id = commit.id, encryptedContent = commit.encryptedContent))
                }
            }
            is CompactionPoint.Handoff -> {
                val resolvedAgentId = agentId
                    ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
                addAll(commit.toResponseHistoryItems(resolvedAgentId, revertClock))
            }
            is CompactionPoint.Summary -> addAll(commit.toResponseHistoryItems())
            is CompactionPoint.Pruned -> {
                for (item in commit.retainedItems) addAll(item.toCompactionRetainedResponseHistoryItems())
                for (item in commit.items) appendCommit(item, retained = true)
            }
            is CompactionPoint.Repaired -> {
                for (item in commit.retainedItems) addAll(item.toCompactionRetainedResponseHistoryItems())
                for (item in commit.items) appendCommit(item, retained = true)
            }
            is StableReasoning -> {
                // Filter out reasoning items without encrypted content (e.g., ACP thoughts or cross-provider reasoning).
                if (includeEncryptedReasoning && !commit.item.encryptedContent.isNullOrBlank()) {
                    add(commit.item)
                }
            }
            else -> addAll(if (agentId == null) commit.toResponseHistoryItems() else commit.toResponseHistoryItems(agentId, revertClock))
        }
    }
}

/**
 * Estimates visible tokens for a list of projected history items. Opaque ciphertext
 * and image URLs are transport bytes, not text tokens; their decoded provider-side
 * costs aren't known locally.
 */
internal fun estimateHistoryItemsTokens(
    input: List<ResponseItem.HistoryItem>,
): Long {
    fun tokens(text: String): Long = (text.length.toLong() + 3L) / 4L
    fun outputTokens(output: FunctionCallOutputPayload): Long = when (val body = output.body) {
        is FunctionCallOutputBody.Text -> tokens(body.text)
        is FunctionCallOutputBody.ContentItems -> body.items.sumOf {
            if (it is FunctionCallOutputContentItem.InputText) tokens(it.text) else 0L
        }
    }
    return input.sumOf { item ->
        1L + when (item) {
            is ResponseItem.Message -> item.content.sumOf { content ->
                when (content) {
                    is ContentItem.InputText -> tokens(content.text)
                    is ContentItem.OutputText -> tokens(content.text)
                    is ContentItem.InputImage -> 0L
                }
            }
            is ResponseItem.AgentMessage -> tokens(item.author) + tokens(item.recipient) + item.content.sumOf { content ->
                when (content) {
                    is AgentMessageInputContent.InputText -> tokens(content.text)
                    is AgentMessageInputContent.EncryptedContent -> 0L
                }
            }
            is ResponseItem.Compaction -> 0L
            is ResponseItem.FunctionCallOutput -> tokens(item.callId) + outputTokens(item.output)
            is ResponseItem.CustomToolCallOutput -> tokens(item.callId) + outputTokens(item.output)
            is ResponseItem.Reasoning -> item.content.orEmpty().sumOf {
                when (it) {
                    is ReasoningItemContent.ReasoningText -> tokens(it.text)
                    is ReasoningItemContent.Text -> tokens(it.text)
                }
            } + item.summary.sumOf {
                when (it) {
                    is ReasoningItemReasoningSummary.SummaryText -> tokens(it.text)
                }
            }
            else -> tokens(item.toString())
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
): Long {
    fun tokens(text: String): Long = (text.length.toLong() + 3L) / 4L
    return tokens(instructions) + tokens(encodeResponsesTools(protocol, tools)) +
        estimateHistoryItemsTokens(input)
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

internal fun List<AgentCommit>.withoutHandoffs(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is CompactionPoint.Handoff -> commit.retainedItems.takeIf { it.isNotEmpty() }
            ?.let { CompactionPoint.Summary("", it) }
        is CompactionPoint.Repaired -> commit.copy(items = commit.items.withoutHandoffs())
        is CompactionPoint.Pruned -> commit.copy(items = commit.items.withoutHandoffs())
        else -> commit
    }
}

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
        is CompactionPoint.Repaired -> commit.items.hasUnreplayableRecord(allowOpaquePrivateHistory)
        is CompactionPoint.Pruned -> commit.items.hasUnreplayableRecord(allowOpaquePrivateHistory)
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

internal fun List<AgentCommit>.containsEncryptedReasoning(): Boolean = any { commit ->
    when (commit) {
        is StableReasoning -> !commit.item.encryptedContent.isNullOrBlank()
        is CompactionPoint.Repaired -> commit.items.containsEncryptedReasoning()
        is CompactionPoint.Pruned -> commit.items.containsEncryptedReasoning()
        else -> false
    }
}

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
