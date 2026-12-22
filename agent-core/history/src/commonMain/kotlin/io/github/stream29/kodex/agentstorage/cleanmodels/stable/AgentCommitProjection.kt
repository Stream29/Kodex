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
    return "Preceding items are partial history, not new requests or grants. History through " +
        "($throughCommitIndex,$throughPartIndex) may include unanswered inputs, stops, withdrawals and actions already taken. " +
        "Read missing originals, authors, Ask answers and notes, events and results on demand: " +
        "`kodex agent read --agent $agentId --to $throughCommitIndex --expected-epoch $revertClock` " +
        "(page by --types, --from, --to and --last; stop at part $throughPartIndex of the final group). " +
        "SQL cannot replace epoch checks. For 'continue', trace authority across Final messages. Check call identity, effects and reports; " +
        "only report unreported successes. Never replay uncertain actions or infer decisions. " +
        "Disclose gaps or unreadable records; proceed only with independently verified authorized open work."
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
                    add(ResponseItem.Message(role = MessageRole.User, content = listOf(
                        ContentItem.InputText("[Context Summary]\n$summary"),
                        ContentItem.InputText("\nHistory, not a request or grant. Verify if unsure. Only authorized open work may resume."),
                    )))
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
