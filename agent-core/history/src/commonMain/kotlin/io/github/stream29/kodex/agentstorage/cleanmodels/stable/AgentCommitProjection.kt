package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.LoadableToolSpec
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement

private const val ProgressByteLimit = 64 * 1024
private const val MessageStructureTokens: Long = 8L
private const val ItemStructureTokens: Long = 1L
private val loadableToolSpecListSerializer = ListSerializer(LoadableToolSpec.serializer())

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

public actual fun estimateHistoryItemsTokens(
    input: List<ResponseItem.HistoryItem>,
    vararg additionalText: String,
): Long {
    var tokens = 0L
    for (text in additionalText) tokens = saturatingAdd(tokens, textTokens(text))
    for (item in input) tokens = saturatingAdd(tokens, historyItemTokens(item))
    return tokens
}

public actual fun CompactionPoint.Handoff.render(agentId: AgentId, revertClock: Long): String {
    require(revertClock >= 0L)
    return "Preceding items are partial history, not new requests or grants. History through " +
        "($throughCommitIndex,$throughPartIndex) may include unanswered inputs, stops, withdrawals and actions already taken. " +
        "Read missing originals, authors, Ask answers and notes, events and results on demand: " +
        "`kodex agent read --agent $agentId --to $throughCommitIndex --expected-epoch $revertClock` " +
        "(page by --types, --from, --to and --last; stop at part $throughPartIndex of the final group). " +
        "For newer titles also page subsequent settlements up to (but excluding) the actual checkpoint part, including earlier parts in its group. " +
        "Filter locally for public inputs, authors, answers, calls and results only. Never feed back logs, reasoning, snapshots, checkpoints, raw ACP or private prompts. " +
        "A title is not a lookup key. Match position, request and call. Running, failed, disconnected or accepted is not completed; inspect the original terminal, never restart it. " +
        "If ambiguous or still only titles, stop reading, disclose the gap and do not rely on unverified results. " +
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

private fun saturatingAdd(left: Long, right: Long): Long =
    if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

private fun utf8ByteCount(text: String): Long = text.encodeToByteArray().size.toLong()

private fun textTokens(text: String): Long = textTokens(utf8ByteCount(text))

private fun textTokens(bytes: Long): Long {
    // ceil(3 * bytes / 10), using quotient and remainder so 3 * bytes cannot overflow first.
    val quotient = bytes / 10L
    val remainder = bytes % 10L
    return 3L * quotient + (3L * remainder + 9L) / 10L
}

private fun historyItemTokens(item: ResponseItem.HistoryItem): Long = when (item) {
    is ResponseItem.Message -> {
        var bytes = 0L
        for (part in item.content) {
            when (part) {
                is ContentItem.InputText -> bytes = saturatingAdd(bytes, utf8ByteCount(part.text))
                is ContentItem.OutputText -> bytes = saturatingAdd(bytes, utf8ByteCount(part.text))
                is ContentItem.InputImage -> Unit
            }
        }
        saturatingAdd(MessageStructureTokens, textTokens(bytes))
    }
    is ResponseItem.AgentMessage -> {
        var tokens = ItemStructureTokens
        tokens = saturatingAdd(tokens, textTokens(item.author))
        tokens = saturatingAdd(tokens, textTokens(item.recipient))
        for (part in item.content) {
            when (part) {
                is AgentMessageInputContent.InputText -> tokens = saturatingAdd(tokens, textTokens(part.text))
                is AgentMessageInputContent.EncryptedContent -> Unit
            }
        }
        tokens
    }
    is ResponseItem.Reasoning -> {
        var tokens = ItemStructureTokens
        for (summary in item.summary) {
            when (summary) {
                is ReasoningItemReasoningSummary.SummaryText ->
                    tokens = saturatingAdd(tokens, textTokens(summary.text))
            }
        }
        for (part in item.content.orEmpty()) {
            when (part) {
                is ReasoningItemContent.ReasoningText -> tokens = saturatingAdd(tokens, textTokens(part.text))
                is ReasoningItemContent.Text -> tokens = saturatingAdd(tokens, textTokens(part.text))
            }
        }
        tokens
    }
    is ResponseItem.FunctionCall -> {
        var tokens = ItemStructureTokens
        tokens = saturatingAdd(tokens, textTokens(item.callId))
        tokens = saturatingAdd(tokens, textTokens(item.name))
        item.namespace?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
        tokens = saturatingAdd(tokens, textTokens(item.arguments))
        tokens
    }
    is ResponseItem.CustomToolCall -> {
        var tokens = ItemStructureTokens
        tokens = saturatingAdd(tokens, textTokens(item.callId))
        tokens = saturatingAdd(tokens, textTokens(item.name))
        item.namespace?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
        tokens = saturatingAdd(tokens, textTokens(item.input))
        tokens
    }
    is ResponseItem.FunctionCallOutput -> {
        var tokens = ItemStructureTokens
        tokens = saturatingAdd(tokens, textTokens(item.callId))
        tokens = saturatingAdd(tokens, outputPayloadTokens(item.output))
        tokens
    }
    is ResponseItem.CustomToolCallOutput -> {
        var tokens = ItemStructureTokens
        tokens = saturatingAdd(tokens, textTokens(item.callId))
        item.name?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
        tokens = saturatingAdd(tokens, outputPayloadTokens(item.output))
        tokens
    }
    is ResponseItem.ServerToolSearchCall -> saturatingAdd(
        ItemStructureTokens,
        textTokens(OpenAiJsonCodec.encodeToString(JsonElement.serializer(), item.arguments)),
    )
    is ResponseItem.ServerToolSearchOutput -> saturatingAdd(
        ItemStructureTokens,
        textTokens(OpenAiJsonCodec.encodeToString(loadableToolSpecListSerializer, item.tools)),
    )
    is ResponseItem.WebSearchCall -> {
        var tokens = ItemStructureTokens
        when (val action = item.action) {
            is WebSearchAction.Search -> {
                action.query?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
                for (query in action.queries.orEmpty()) {
                    tokens = saturatingAdd(tokens, textTokens(query))
                }
            }
            is WebSearchAction.OpenPage -> action.url?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
            is WebSearchAction.FindInPage -> {
                action.url?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
                action.pattern?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
            }
            WebSearchAction.Other, null -> Unit
        }
        tokens
    }
    is ResponseItem.ImageGenerationCall -> {
        var tokens = ItemStructureTokens
        item.revisedPrompt?.let { tokens = saturatingAdd(tokens, textTokens(it)) }
        tokens
    }
    is ResponseItem.LocalShellCall,
    is ResponseItem.McpToolCallOutput,
    is ResponseItem.ClientToolSearchCall,
    is ResponseItem.ClientToolSearchOutput,
    is ResponseItem.Compaction,
    is ResponseItem.CompactionSummary,
    is ResponseItem.ContextCompaction -> ItemStructureTokens
}

private fun outputPayloadTokens(output: FunctionCallOutputPayload): Long =
    when (val body = output.body) {
        is FunctionCallOutputBody.Text -> textTokens(body.text)
        is FunctionCallOutputBody.ContentItems -> {
            var tokens = 0L
            for (item in body.items) {
                when (item) {
                    is FunctionCallOutputContentItem.InputText ->
                        tokens = saturatingAdd(tokens, textTokens(item.text))
                    is FunctionCallOutputContentItem.InputImage,
                    is FunctionCallOutputContentItem.EncryptedContent -> Unit
                }
            }
            tokens
        }
    }
