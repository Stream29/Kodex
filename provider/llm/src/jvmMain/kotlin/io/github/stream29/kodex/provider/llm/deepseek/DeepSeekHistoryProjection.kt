package io.github.stream29.kodex.provider.llm.deepseek

import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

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

internal fun StableReasoning.plaintext(): ResponseItem.Reasoning? {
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
    boundaries: Set<Int> = emptySet(),
    retainedProgress: Boolean = false,
): List<ResponseItem.HistoryItem> = buildList {
    val writer = DeepSeekProjectionWriter(this, model)
    commits.forEachIndexed { index, commit ->
        if (index in boundaries) writer.closeSegment()
        writer.append(commit, index, retainedProgress)
    }
    writer.closeSegment()
}

/** Project a checkpoint-separated window; [boundaries] and [groups] index [active] only. */
internal fun projectDeepSeekHistory(
    history: List<CompactionRetainedItem>,
    artifact: CompactionPoint?,
    active: List<AgentCommit>,
    model: OpenAiModelId,
    boundaries: Set<Int> = emptySet(),
    groups: List<CompactionGroup> = emptyList(),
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
    var previousEnd = 0
    for (group in groups) {
        require(group.first >= previousEnd && group.end <= active.size)
        previousEnd = group.end
    }
    return buildList {
        val writer = DeepSeekProjectionWriter(this, model)
        writer.appendExpanded(history, artifact, active, fixedPosition = null, boundaries = boundaries, groups = groups)
    }
}

private class DeepSeekProjectionWriter(
    private val out: MutableList<ResponseItem.HistoryItem>,
    private val model: OpenAiModelId,
) {
    private val outputs = mutableListOf<ResponseItem.ToolCallOutput>()
    private val ids = mutableSetOf<String>()
    private val annotations = mutableListOf<Pair<Int, ResponseItem.Message>>()
    private var leading = false

    fun closeSegment() {
        if (outputs.isEmpty()) {
            // Without a following tool call the notices stay where they occurred.
            for ((index, notice) in annotations.asReversed()) out.add(index, notice)
        } else {
            out.addAll(outputs)
            for ((_, notice) in annotations) out.add(notice)
            outputs.clear()
            ids.clear()
        }
        annotations.clear()
        leading = false
    }

    fun appendExpanded(
        history: List<CompactionRetainedItem>,
        artifact: CompactionPoint?,
        active: List<AgentCommit>,
        fixedPosition: Int?,
        boundaries: Set<Int>,
        groups: List<CompactionGroup>,
    ) {
        closeSegment()
        for (item in history) appendRetained(item)
        if (artifact != null) appendArtifact(artifact, fixedPosition ?: 0)
        val generationStarts = mutableSetOf<Int>()
        val generationEnds = mutableSetOf<Int>()
        for (group in groups) {
            if (group.role == CompactionRole.Generation) {
                generationStarts += group.first
                generationEnds += group.end
            }
        }
        active.forEachIndexed { index, commit ->
            if (index in boundaries || index in generationEnds || (index in generationStarts && outputs.isNotEmpty())) {
                closeSegment()
            }
            append(commit, fixedPosition ?: index, retainedProgress = false)
        }
        closeSegment()
    }

    private fun appendRetained(item: CompactionRetainedItem) {
        out.addAll(item.toDeepSeekHistoryItems())
    }

    private fun appendArtifact(artifact: CompactionPoint, position: Int) {
        when (artifact) {
            is CompactionPoint.Handoff -> error("Render Handoff with the current agent before projection")
            is CompactionPoint.Native -> throw ReplayProjectionFailure(
                position, "DeepSeek cannot read a native checkpoint.",
            )
            is CompactionPoint.Summary ->
                out.addAll(artifact.copy(retainedItems = emptyList(), windowState = null).toResponseHistoryItems())
            is CompactionPoint.Pruned, is CompactionPoint.Repaired -> error("Unexpected unexpanded container")
        }
    }

    fun append(commit: AgentCommit, position: Int, retainedProgress: Boolean) {
        if (retainedProgress && commit is IndexEvent.NoSteer.ProgressNote) {
            commit.formatRetainedProgressNote()?.let {
                if (leading || outputs.isNotEmpty()) annotations += out.size to userFact(it) else out.add(userFact(it))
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
                if (leading || outputs.isNotEmpty()) annotations += out.size to notice else out.add(notice)
            }
            is StableAcpToolCall -> {
                // An external result is a portable assistant fact, not a local call to issue.
                closeSegment()
                out.addAll(commit.toResponseHistoryItems())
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
                out.add(when (call) {
                    is ResponseItem.FunctionCall -> call.copy(id = null)
                    is ResponseItem.CustomToolCall -> call.copy(id = null)
                })
                outputs += when (output) {
                    is ResponseItem.FunctionCallOutput -> output.copy(id = null)
                    is ResponseItem.CustomToolCallOutput -> output.copy(id = null)
                }
            }
            is StableReasoning, is AssistantMessage -> {
                if (outputs.isNotEmpty()) closeSegment()
                leading = true
                if (commit is StableReasoning) {
                    commit.plaintext()?.let { out.add(it) }
                } else {
                    val message = commit as AssistantMessage
                    if (message.content.isNotEmpty()) {
                        out.add(ResponseItem.Message(role = MessageRole.Assistant, content = message.content))
                    }
                }
            }
            is CompactionPoint -> {
                val window = commit.expandWindow()
                if (window.ambiguous) reject("Ambiguous legacy checkpoint boundaries.")
                appendExpanded(
                    window.history,
                    window.artifact,
                    window.active,
                    fixedPosition = position,
                    boundaries = emptySet(),
                    groups = window.windowState?.groups.orEmpty(),
                )
            }
            else -> {
                closeSegment()
                when (commit) {
                    is StableAgentMessage -> out.add(
                        commit.userMessageOrNull() ?: reject("Encrypted agent message cannot be replayed."),
                    )
                    else -> {
                        if (commit is IndexEvent.NoSteer.LegacyDeveloperMessage && model.value != "deepseek-flash") {
                            reject("This model does not preserve the historical developer role.")
                        }
                        out.addAll(commit.toResponseHistoryItems())
                    }
                }
            }
        }
    }
}

/** A suffix can start inside a segment. Its cost is additive and needs no pairing/boundary checks. */
internal fun estimateDeepSeekSuffix(prepared: List<AgentCommit>): Long {
    var total = 0L
    for (commit in prepared) {
        if (commit.commitType !in CommitType.IndexCommitTypes && commit.commitType !in CommitType.WorkCommitTypes ||
            commit is Resume
        ) continue
        val cost = when (commit) {
            is CompactionPoint -> estimateDeepSeekCheckpoint(commit)
            is StableReasoning -> estimateHistoryItemsTokens(listOfNotNull(commit.plaintext()))
            is IndexEvent.NoSteer.SubagentCreated -> estimateHistoryItemsTokens(listOf(commit.userEvent()))
            is StableAgentMessage -> estimateHistoryItemsTokens(
                commit.userMessageOrNull()?.let { listOf(it) } ?: commit.toResponseHistoryItems(),
            )
            else -> estimateHistoryItemsTokens(commit.toResponseHistoryItems())
        }
        if (cost > Long.MAX_VALUE - total) return Long.MAX_VALUE
        total += cost
    }
    return total
}

private fun CompactionRetainedItem.toDeepSeekHistoryItems(): List<ResponseItem.HistoryItem> =
    when (this) {
        is IndexEvent.NoSteer.ProgressNote -> formatRetainedProgressNote()?.let { listOf(userFact(it)) }.orEmpty()
        is IndexEvent.NoSteer.SubagentCreated -> listOf(userEvent())
        is AssistantMessage -> if (content.isEmpty()) {
            emptyList()
        } else {
            listOf(ResponseItem.Message(role = MessageRole.Assistant, content = content))
        }
        is ToolIntentTitle,
        is StableSubagentAskEvent,
        is StableUserMessage,
        is StableAskUserEvent,
        is StableScheduleEvent,
        is StableSubagentCompletedEvent,
        -> toCompactionRetainedResponseHistoryItems()
    }

private fun estimateDeepSeekCheckpoint(point: CompactionPoint): Long {
    val window = point.expandWindow()
    if (window.ambiguous) {
        throw ReplayProjectionFailure(0, "Ambiguous legacy checkpoint boundaries.")
    }
    var total = 0L
    fun addCost(cost: Long) {
        total = if (cost > Long.MAX_VALUE - total) Long.MAX_VALUE else total + cost
    }
    for (item in window.history) {
        addCost(estimateHistoryItemsTokens(item.toDeepSeekHistoryItems()))
    }
    when (val boundary = window.artifact) {
        is CompactionPoint.Native -> addCost(
            estimateHistoryItemsTokens(listOf(ResponseItem.Compaction(id = boundary.id, encryptedContent = boundary.encryptedContent))),
        )
        is CompactionPoint.Summary, is CompactionPoint.Handoff ->
            addCost(estimateHistoryItemsTokens(boundary.toResponseHistoryItems()))
        is CompactionPoint.Pruned, is CompactionPoint.Repaired -> error("Unexpected unexpanded container")
        null -> Unit
    }
    addCost(estimateDeepSeekSuffix(window.active))
    return total
}
