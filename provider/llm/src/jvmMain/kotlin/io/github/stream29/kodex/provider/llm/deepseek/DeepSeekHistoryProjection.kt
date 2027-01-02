package io.github.stream29.kodex.provider.llm.deepseek

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

private const val DeepSeekOpaqueNativeFallbackSummary: String =
    "Your context window has been compacted. The preceding messages are selected excerpts from your conversation history.\n\n" +
        "Earlier private checkpoint content cannot be replayed on this target."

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
    agentId: AgentId? = null,
    revertClock: Long = 0L,
    checkpointPosition: HistoryPosition? = null,
): List<ResponseItem.HistoryItem> = buildList {
    val writer = DeepSeekProjectionWriter(this, model, agentId, revertClock, checkpointPosition)
    commits.forEachIndexed { index, commit ->
        if (index in boundaries) writer.closeSegment()
        if (commit is CompactionPoint) {
            if (index != 0) {
                throw ReplayProjectionFailure(index, "CompactionPoint is only permitted as the sole top-level window checkpoint.")
            }
            writer.appendWindow(commit, fixedPosition = index)
        } else {
            writer.append(commit, index, retainedProgress)
        }
    }
    writer.closeSegment()
}

/** Project one strict top-level [ModelWindow] (at most one [CompactionPoint] + strict suffix). */
internal fun projectDeepSeekHistory(
    window: ModelWindow,
    model: OpenAiModelId,
    boundaries: Set<Int> = emptySet(),
    retainedProgress: Boolean = false,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): List<ResponseItem.HistoryItem> {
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
    return buildList {
        val writer = DeepSeekProjectionWriter(this, model, agentId, revertClock, cpRow?.position)
        if (point != null) {
            writer.appendWindow(point, fixedPosition = 0)
        }
        window.suffix.forEachIndexed { index, row ->
            if (index in boundaries) writer.closeSegment()
            writer.append(row.commit, index, retainedProgress)
        }
        writer.closeSegment()
    }
}

private class DeepSeekProjectionWriter(
    private val out: MutableList<ResponseItem.HistoryItem>,
    private val model: OpenAiModelId,
    private val agentId: AgentId?,
    private val revertClock: Long,
    private val checkpointPosition: HistoryPosition?,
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

    fun appendWindow(point: CompactionPoint, fixedPosition: Int) {
        closeSegment()
        for (item in point.retainedItems) out.addAll(item.toDeepSeekHistoryItems())
        point.artifact?.let(::appendArtifact)
        val generationStarts = mutableSetOf<Int>()
        val generationEnds = mutableSetOf<Int>()
        for (group in point.windowState.groups) {
            if (group.role == CompactionRole.Generation) {
                generationStarts += group.first
                generationEnds += group.end
            }
        }
        point.active.forEachIndexed { index, commit ->
            if (index in generationEnds || (index in generationStarts && outputs.isNotEmpty())) {
                closeSegment()
            }
            append(commit, fixedPosition, retainedProgress = false)
        }
        closeSegment()
    }

    private fun appendArtifact(artifact: CompactionPoint.Artifact) {
        val summary = when (artifact) {
            is CompactionPoint.Handoff -> {
                val id = agentId ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
                CompactionPoint.Summary(artifact.render(id, revertClock))
            }
            is CompactionPoint.Native -> {
                val pos = checkpointPosition
                val text = if (pos != null && agentId != null) {
                    CompactionPoint.Handoff(pos.commitIndex, pos.partIndex).render(agentId, revertClock)
                } else {
                    DeepSeekOpaqueNativeFallbackSummary
                }
                CompactionPoint.Summary(text)
            }
            is CompactionPoint.Summary -> artifact
        }
        if (summary.summary.isNotBlank()) {
            out.addAll(CompactionPoint(emptyList(), summary, emptyList(), CompactionWindowState(v = 1)).toResponseHistoryItems())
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
            is CompactionPoint -> reject("Unexpected checkpoint inside active work.")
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
internal fun estimateDeepSeekSuffix(
    prepared: List<AgentCommit>,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): Long {
    var total = 0L
    for (commit in prepared) {
        if (commit.commitType !in CommitType.IndexCommitTypes && commit.commitType !in CommitType.WorkCommitTypes ||
            commit is Resume
        ) continue
        val cost = when (commit) {
            is CompactionPoint -> estimateDeepSeekCheckpoint(commit, agentId, revertClock)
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

private fun estimateDeepSeekCheckpoint(point: CompactionPoint, agentId: AgentId?, revertClock: Long): Long {
    var total = 0L
    fun addCost(cost: Long) {
        total = if (cost > Long.MAX_VALUE - total) Long.MAX_VALUE else total + cost
    }
    for (item in point.retainedItems) {
        addCost(estimateHistoryItemsTokens(item.toDeepSeekHistoryItems()))
    }
    val state = CompactionWindowState(v = 1)
    when (val boundary = point.artifact) {
        is CompactionPoint.Native -> addCost(
            estimateHistoryItemsTokens(
                CompactionPoint(emptyList(), CompactionPoint.Summary(DeepSeekOpaqueNativeFallbackSummary), emptyList(), state).toResponseHistoryItems(),
            ),
        )
        is CompactionPoint.Summary -> if (boundary.summary.isNotBlank()) {
            addCost(estimateHistoryItemsTokens(CompactionPoint(emptyList(), boundary, emptyList(), state).toResponseHistoryItems()))
        }
        is CompactionPoint.Handoff -> if (agentId != null) {
            val rendered = CompactionPoint.Summary(boundary.render(agentId, revertClock))
            addCost(estimateHistoryItemsTokens(CompactionPoint(emptyList(), rendered, emptyList(), state).toResponseHistoryItems()))
        }
        null -> Unit
    }
    addCost(estimateDeepSeekSuffix(point.active, agentId, revertClock))
    return total
}
