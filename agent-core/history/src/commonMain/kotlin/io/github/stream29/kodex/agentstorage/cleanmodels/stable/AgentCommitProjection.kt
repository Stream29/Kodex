package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem

private const val ProgressByteLimit = 64 * 1024

public actual fun progressNoteProblem(message: String): String? {
    if (message.isBlank()) return "Commit message must not be blank."
    if ('\u0000' in message) return "Commit message must not contain NUL."
    if (message.encodeToByteArray().size > ProgressByteLimit) return "Commit message must not exceed 64 KiB in UTF-8."
    return null
}

public actual fun IndexEvent.NoSteer.ProgressNote.formatRetainedProgressNote(): String? =
    if (systemNotice) null else "[Progress Note] $message"

public actual fun CompactionRetainedItem.toCompactionRetainedResponseHistoryItems(): List<ResponseItem.HistoryItem> {
    if (this !is IndexEvent.NoSteer.ProgressNote) return toResponseHistoryItems()
    val text = formatRetainedProgressNote() ?: return emptyList()
    return listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(text))))
}

public actual fun CompactionPoint.Handoff.render(agentId: AgentId, revertClock: Long): String {
    require(revertClock >= 0L)
    return "Prior history through ($throughCommitIndex,$throughPartIndex) was omitted or pruned from this window. " +
        "Read full history on demand with " +
        "`kodex agent read --agent $agentId --to $throughCommitIndex --expected-epoch $revertClock` " +
        "or `kodex agent sql --query 'SELECT commit_index, part_index, commit_type, payload FROM agent_commits " +
        "WHERE agent_id = $agentId AND (commit_index, part_index) <= ($throughCommitIndex,$throughPartIndex) " +
        "ORDER BY commit_index DESC, part_index DESC LIMIT 20'`."
}

public actual fun AgentCommit.toResponseHistoryItems(agentId: AgentId, revertClock: Long): List<ResponseItem.HistoryItem> =
    project { render(agentId, revertClock) }

public actual fun AgentCommit.toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
    project { throw IllegalArgumentException("Handoff projection requires current agentId and revertClock.") }

private fun AgentCommit.project(handoff: CompactionPoint.Handoff.() -> String): List<ResponseItem.HistoryItem> =
    when (this) {
        is CompactionPoint -> buildList {
            for (record in retainedItems) addAll(record.toCompactionRetainedResponseHistoryItems())
            when (this@project) {
                is CompactionPoint.Native -> add(ResponseItem.Compaction(id = id, encryptedContent = encryptedContent))
                is CompactionPoint.Summary -> if (summary.isNotBlank()) {
                    add(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("[Context Summary]\n$summary"))))
                }
                is CompactionPoint.Handoff -> add(ResponseItem.Message(
                    role = MessageRole.Developer, content = listOf(ContentItem.InputText(handoff())),
                ))
                is CompactionPoint.Pruned -> for (record in items) addAll(record.replay(handoff))
                is CompactionPoint.Repaired -> for (record in items) addAll(record.replay(handoff))
            }
        }
        is IndexEvent.Steer.TurnAborted -> stopHistoryItems()
        is IndexEvent.NoSteer.ProgressNote, is IndexEvent.NoSteer.FailureNotice,
        is IndexEvent.NoSteer.CompactionRejected, is AgentLifecycleCommit, is UnknownWork,
        is StableGeminiModelSteps, is ArchivedLog -> emptyList()
        is StableUserMessage -> toResponseHistoryItems()
        is StableAskUserEvent -> toResponseHistoryItems()
        is StableScheduleEvent -> toResponseHistoryItems()
        is StableTerminalExitedEvent -> toResponseHistoryItems()
        is Work.Event -> listOf(ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText(notice)),
        ))
        is IndexEvent.NoSteer.SubagentCreated -> toResponseHistoryItems()
        is StableSubagentCompletedEvent -> toResponseHistoryItems()
        is StableSubagentAskEvent -> toResponseHistoryItems()
        is AssistantMessage -> toResponseHistoryItems()
        is IndexEvent.NoSteer.LegacyDeveloperMessage -> toResponseHistoryItems()
        is StableAgentMessage -> toResponseHistoryItems()
        is StableReasoning -> toResponseHistoryItems()
        is StableSpawnTerminal -> toResponseHistoryItems()
        is StableAwait -> toResponseHistoryItems()
        is StablePatch -> toResponseHistoryItems()
        is StableReadMedia -> toResponseHistoryItems()
        is StableFallbackJsonTool -> toResponseHistoryItems()
        is StableAcpToolCall -> toResponseHistoryItems()
        is StableInvalidToolCall -> toResponseHistoryItems()
        is StableServerToolSearch -> toResponseHistoryItems()
        is StableWebSearchCall -> toResponseHistoryItems()
        is StableImageGenerationCall -> toResponseHistoryItems()
        is Snapshot, is LlmRequestMeta, is Continuation, is StableRetry, is StableResponsesObservation ->
            throw IllegalArgumentException("Commit ${commitType.wireName} is not a conversation record.")
    }

private fun AgentCommit.replay(handoff: CompactionPoint.Handoff.() -> String): List<ResponseItem.HistoryItem> =
    if (this is CompactionRetainedItem) toCompactionRetainedResponseHistoryItems() else project(handoff)
