package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

/** The position refers to the source window, before expanding or reordering any records. */
internal class ReplayProjectionFailure(
    val position: Int,
    detail: String,

) : IllegalArgumentException("Replay at window[$position]: $detail")

internal fun ResponseItem.ToolCall.checkDeepSeekCall(position: Int) {
    val supported = when (this) {
        is ResponseItem.FunctionCall -> namespace == null && name.isNotBlank()
        is ResponseItem.CustomToolCall -> namespace == null && name == ApplyPatchTools.Name
        is ResponseItem.ClientToolSearchCall -> false
    }
    if (!supported || callId.isBlank()) {
        throw ReplayProjectionFailure(position, "Unsupported DeepSeek tool, namespace or missing call_id.")
    }
}

private fun StableReasoning.plaintext(): ResponseItem.Reasoning? {
    val text = item.content.orEmpty().mapNotNull { part ->
        val value = when (part) {
            is ReasoningItemContent.ReasoningText -> part.text
            is ReasoningItemContent.Text -> part.text
        }
        value.takeIf { it.isNotBlank() }?.let { ReasoningItemContent.ReasoningText(it) }
    }
    return if (text.isEmpty()) null else ResponseItem.Reasoning(content = text)
}

private fun userFact(text: String) = ResponseItem.Message(
    role = MessageRole.User, content = listOf(ContentItem.InputText(text)),
)

private fun IndexEvent.NoSteer.SubagentCreated.userEvent(): ResponseItem.Message {
    val message = toResponseHistoryItems().single() as ResponseItem.Message
    return userFact("[Event] ${(message.content.single() as ContentItem.InputText).text}")
}

private fun StableAgentMessage.userMessageOrNull(): ResponseItem.Message? {
    if (content.any { it !is AgentMessageInputContent.InputText }) return null
    val body = content.joinToString("\n") { (it as AgentMessageInputContent.InputText).text }
    return userFact("[Agent message: $author -> $recipient]\n$body")
}

/** Project directly from commits: OpenAI replay has already discarded plaintext reasoning. */
internal fun projectDeepSeekHistory(
    commits: List<AgentCommit>,
    model: OpenAiModelId,
): List<ResponseItem.HistoryItem> = buildList {
    val outputs = mutableListOf<ResponseItem.ToolCallOutput>()
    val ids = mutableSetOf<String>()
    val annotations = mutableListOf<Pair<Int, ResponseItem.Message>>()
    var leading = false
    var lostBoundary: Int? = null

    fun closeSegment() {
        if (outputs.isEmpty()) {
            // Without a following tool call the notices stay where they occurred.
            for ((index, notice) in annotations.asReversed()) add(index, notice)
        } else {
            addAll(outputs)
            for ((_, notice) in annotations) add(notice)
            outputs.clear()
            ids.clear()
        }
        annotations.clear()
        leading = false
    }

    fun append(commit: AgentCommit, position: Int, retained: Boolean = false) {
        if (retained && commit is IndexEvent.NoSteer.ProgressNote) {
            val note = commit
            note.formatRetainedProgressNote()?.let {
                if (leading || outputs.isNotEmpty()) annotations += size to userFact(it) else add(userFact(it))
            }
            return
        }
        if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) return
        fun reject(detail: String): Nothing = throw ReplayProjectionFailure(position, detail)
        when (commit) {
            is IndexEvent.NoSteer.ProgressNote,
            is IndexEvent.NoSteer.FailureNotice,
            is IndexEvent.NoSteer.CompactionRejected -> return
            is IndexEvent.NoSteer.SubagentCreated -> {
                val notice = commit.userEvent()
                if (leading || outputs.isNotEmpty()) annotations += size to notice else add(notice)
            }
            is AgentCommit.CompletedTool -> {
                val id = commit.callId ?: reject("Hosted tools cannot be replayed by DeepSeek.")
                val items = commit.toResponseHistoryItems()
                val call = items.firstOrNull() as? ResponseItem.ToolCall ?: reject("Missing local call.")
                val output = items.getOrNull(1) as? ResponseItem.ToolCallOutput ?: reject("Missing local result.")
                call.checkDeepSeekCall(position)
                if (items.size != 2 || call.callId != id || output.callId != id || !ids.add(id) ||
                    !(call is ResponseItem.FunctionCall && output is ResponseItem.FunctionCallOutput ||
                        call is ResponseItem.CustomToolCall && output is ResponseItem.CustomToolCallOutput)
                ) reject("Duplicate or mismatched local tool pair.")
                if (outputs.isEmpty() && lastOrNull() is ResponseItem.ToolCallOutput && lostBoundary == null) {
                    lostBoundary = position
                }
                add(call)
                outputs += output
            }
            is StableReasoning, is AssistantMessage -> {
                if (outputs.isNotEmpty()) closeSegment()
                leading = true
                if (commit is StableReasoning) {
                    commit.plaintext()?.let { add(it) }
                } else {
                    val message = commit as AssistantMessage
                    if (message.content.isNotEmpty()) {
                        add(ResponseItem.Message(role = MessageRole.Assistant, content = message.content))
                    }
                }
            }
            else -> {
                closeSegment()
                when (commit) {
                    is CompactionPoint -> {
                        for (retained in commit.retainedItems) append(retained, position, retained = true)
                        closeSegment()
                        when (commit) {
                            is CompactionPoint.Handoff -> error("Render Handoff with the current agent before projection")
                            is CompactionPoint.Pruned -> commit.items.forEach { append(it, position, true) }
                            is CompactionPoint.Repaired -> commit.items.forEach { append(it, position, true) }
                            is CompactionPoint.Native -> throw ReplayProjectionFailure(
                                position, "DeepSeek cannot read a native checkpoint.",

                            )
                            is CompactionPoint.Summary -> addAll(commit.copy(retainedItems = emptyList()).toResponseHistoryItems())
                        }
                    }
                    is StableAgentMessage -> add(
                        commit.userMessageOrNull() ?: reject("Encrypted agent message cannot be replayed."),
                    )
                    else -> {
                        if (commit is StableUserMessage) lostBoundary = null
                        if (commit is IndexEvent.NoSteer.LegacyDeveloperMessage && model.value != "deepseek-flash") {
                            reject("This model does not preserve the historical developer role.")
                        }
                        addAll(commit.toResponseHistoryItems())
                    }
                }
            }
        }
    }
    commits.forEachIndexed { index, commit -> append(commit, index) }
    closeSegment()
    lostBoundary?.let {
        throw ReplayProjectionFailure(it, "The active tool rounds lose their separating message or reasoning.")
    }
}

/** A suffix can start inside a segment. Its cost is additive and needs no pairing/boundary checks. */
internal fun estimateResponsesSuffixTokens(
    commits: List<AgentCommit>,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): Long {
    val prepared = if (agentId != null) {
        commits.renderHandoffs(agentId, revertClock)
    } else {
        commits.withoutHandoffs()
    }
    if (protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
        return estimateHistoryItemsTokens(ModelHistoryProjection(agentId, revertClock).project(prepared))
    }
    var total = 0L
    for (commit in prepared) {
        if (commit.commitType !in CommitType.IndexCommitTypes && commit.commitType !in CommitType.WorkCommitTypes ||
            commit is Resume
        ) continue
        val items = when (commit) {
            is StableReasoning -> listOfNotNull(commit.plaintext())
            is IndexEvent.NoSteer.SubagentCreated -> listOf(commit.userEvent())
            is StableAgentMessage -> commit.userMessageOrNull()?.let { listOf(it) } ?: commit.toResponseHistoryItems()
            else -> commit.toResponseHistoryItems()
        }
        val cost = estimateHistoryItemsTokens(items)
        if (cost > Long.MAX_VALUE - total) return Long.MAX_VALUE
        total += cost
    }
    return total
}
