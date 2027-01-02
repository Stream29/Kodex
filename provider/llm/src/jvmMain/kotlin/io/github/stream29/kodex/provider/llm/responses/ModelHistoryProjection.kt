package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionWindowState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateHistoryItemsTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.render
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toCompactionRetainedResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.encodeResponsesTools
import io.github.stream29.kodex.provider.llm.PrivateAuthorizationTarget
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.provider.llm.isPrivateContentReusable

private const val OpaqueNativeFallbackSummary: String =
    "Your context window has been compacted. The preceding messages are selected excerpts from your conversation history.\n\n" +
        "Earlier private checkpoint content cannot be replayed on this target."

/**
 * Projects the semantic state track into Responses history. Continuation, pending
 * records and observations are not model input.
 *
 * - Enforces one top-level [CompactionPoint] followed by a strict non-checkpoint suffix.
 * - Projects historical [CompactionRetainedItem] leaves separately from active commits.
 * - Degrades private checkpoint ciphertext to readable form when provenance proof is absent or fails [privateTarget].
 * - Filters `StableReasoning` items that lack valid or trusted encrypted content.
 * - Projects `StableAcpToolCall` as readable title + summary text only (no raw protocol payloads).
 */
internal class ModelHistoryProjection(
    private val agentId: AgentId? = null,
    private val revertClock: Long = 0L,
    private val privateTarget: PrivateAuthorizationTarget? = null,
    private val checkpointPosition: HistoryPosition? = null,
) {
    fun project(window: ModelWindow): List<ResponseItem.HistoryItem> {
        val cpRow = window.checkpoint
        val point = cpRow?.commit as? CompactionPoint
        if (cpRow != null && point == null) {
            throw ReplayProjectionFailure(0, "ModelWindow checkpoint must be a single CompactionPoint.")
        }
        var prev: HistoryPosition? = cpRow?.position
        for ((index, row) in window.suffix.withIndex()) {
            if (row.commit is CompactionPoint) {
                throw ReplayProjectionFailure(index, "CompactionPoint is only permitted as the sole top-level window checkpoint.")
            }
            if (prev != null && row.position <= prev) {
                throw ReplayProjectionFailure(index, "ModelWindow suffix parts must be strictly ordered after checkpoint.")
            }
            prev = row.position
        }
        val effectiveCpPosition = cpRow?.position ?: checkpointPosition
        return buildList {
            if (point != null) {
                appendWindow(point.retainedItems, point.artifact, point.active, point.windowState.privateBinding, effectiveCpPosition)
            }
            for (row in window.suffix) appendCommit(row.commit, allowEncryptedReasoning = privateTarget == null)
        }
    }

    fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for ((index, commit) in commits.withIndex()) {
            if (commit is CompactionPoint) {
                if (index != 0) {
                    throw ReplayProjectionFailure(index, "CompactionPoint is only permitted as the sole top-level window checkpoint.")
                }
                appendWindow(commit.retainedItems, commit.artifact, commit.active, commit.windowState.privateBinding, checkpointPosition)
            } else {
                appendCommit(commit, allowEncryptedReasoning = privateTarget == null)
            }
        }
    }

    private fun isCheckpointPrivateTrusted(binding: CompactionPrivateBinding?, position: HistoryPosition?): Boolean {
        val target = privateTarget
        return if (target != null) isPrivateContentReusable(target, binding, position) else binding != null
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendWindow(
        history: List<CompactionRetainedItem>,
        artifact: CompactionPoint.Artifact?,
        active: List<AgentCommit>,
        privateBinding: CompactionPrivateBinding?,
        position: HistoryPosition?,
    ) {
        val trusted = isCheckpointPrivateTrusted(privateBinding, position)
        for (item in history) addAll(item.toCompactionRetainedResponseHistoryItems())
        if (artifact != null) appendArtifact(artifact, trusted, position)
        val allowActiveEncrypted = if (privateTarget != null) trusted else true
        for (item in active) appendCommit(item, allowEncryptedReasoning = allowActiveEncrypted)
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendArtifact(
        artifact: CompactionPoint.Artifact,
        privateTrusted: Boolean,
        position: HistoryPosition?,
    ) {
        when (artifact) {
            is CompactionPoint.Native ->
                if (privateTrusted && artifact.encryptedContent.isNotBlank()) {
                    add(ResponseItem.Compaction(id = artifact.id, encryptedContent = artifact.encryptedContent))
                } else if (position != null && agentId != null) {
                    add(ResponseItem.Message(
                        role = MessageRole.Developer,
                        content = listOf(ContentItem.InputText(CompactionPoint.Handoff(position.commitIndex, position.partIndex).render(agentId, revertClock))),
                    ))
                } else {
                    addAll(CompactionPoint(emptyList(), CompactionPoint.Summary(OpaqueNativeFallbackSummary), emptyList(), CompactionWindowState(v = 1)).toResponseHistoryItems())
                }
            is CompactionPoint.Handoff -> {
                val resolvedAgentId = agentId
                    ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
                add(ResponseItem.Message(
                    role = MessageRole.Developer,
                    content = listOf(ContentItem.InputText(artifact.render(resolvedAgentId, revertClock))),
                ))
            }
            is CompactionPoint.Summary ->
                if (artifact.summary.isNotBlank()) {
                    addAll(CompactionPoint(emptyList(), artifact, emptyList(), CompactionWindowState(v = 1)).toResponseHistoryItems())
                }
        }
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendCommit(commit: AgentCommit, allowEncryptedReasoning: Boolean) {
        if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) return
        when (commit) {
            is CompactionPoint ->
                throw ReplayProjectionFailure(0, "Unexpected checkpoint inside active work.")
            is StableReasoning -> {
                // Filter out reasoning items without encrypted content (e.g., ACP thoughts or cross-provider reasoning).
                if (allowEncryptedReasoning && !commit.item.encryptedContent.isNullOrBlank()) {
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

internal fun List<AgentCommit>.withoutHandoffs(): List<AgentCommit> = map { commit ->
    if (commit is CompactionPoint && commit.artifact is CompactionPoint.Handoff) commit.copy(artifact = null) else commit
}
