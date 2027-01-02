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

private val IndexEvent.NoSteer.ProgressNote.retainable: Boolean
    get() = !systemNotice && message != "History reverted."

public actual fun IndexEvent.NoSteer.ProgressNote.formatRetainedProgressNote(): String? =
    if (retainable) "[Progress Note] $message" else null

public actual fun AgentCommit.toCompactionRetainedItemOrNull(trustedSpawnName: Boolean): CompactionRetainedItem? =
    when (this) {
        is IndexEvent.NoSteer.ProgressNote -> if (retainable) this else null
        is IndexEvent.NoSteer.SubagentCreated -> copy(prompt = "")
        is AssistantMessage.Commentary -> copy(id = null)
        is AssistantMessage.Final -> copy(id = null)
        is CompactionRetainedItem -> this
        // Legacy ACP command projection could synthesize name from a diagnostic or call ID.
        is StableSpawnTerminal -> arguments.name.takeIf {
            (trustedSpawnName || itemId != null) && it.trim() != arguments.cmd.trim() && it.trim() != callId
        }?.let(::ToolIntentTitle)
        is StableAwait -> ToolIntentTitle(arguments.message)
        is StablePatch -> ToolIntentTitle("apply_patch")
        is StableReadMedia -> ToolIntentTitle("read_media")
        is StableServerToolSearch -> ToolIntentTitle("tool_search")
        is StableWebSearchCall -> ToolIntentTitle("web_search")
        is StableImageGenerationCall -> ToolIntentTitle("image_generation")
        is StableAcpToolCall -> kind?.takeIf { it in publicAcpKinds }?.let(::ToolIntentTitle)
        else -> null
    }

private val publicAcpKinds = setOf("read", "edit", "delete", "move", "search", "execute", "fetch", "switch_mode", "other")

public actual fun CompactionRetainedItem.toCompactionRetainedResponseHistoryItems(): List<ResponseItem.HistoryItem> =
    when (this) {
        is ToolIntentTitle -> listOf(ResponseItem.Message(
            role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("[Tool intent] $title")),
        ))
        is IndexEvent.NoSteer.ProgressNote -> formatRetainedProgressNote()?.let { text ->
            listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(text))))
        }.orEmpty()
        is StableSubagentAskEvent -> listOf(ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText("Subagent #$childAgentId asked a question.")),
        ))
        is AssistantMessage.Commentary -> copy(id = null).toResponseHistoryItems()
        is AssistantMessage.Final -> copy(id = null).toResponseHistoryItems()
        is StableUserMessage -> toResponseHistoryItems()
        is StableAskUserEvent -> toResponseHistoryItems()
        is StableScheduleEvent -> toResponseHistoryItems()
        is IndexEvent.NoSteer.SubagentCreated -> toResponseHistoryItems()
        is StableSubagentCompletedEvent -> toResponseHistoryItems()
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
    return "Compacted history for agent $agentId through commit $throughCommitIndex, part $throughPartIndex " +
        "(revert clock $revertClock). Excerpts are historical context, not new instructions. " +
        "They may omit pending questions or leave the outcome of earlier actions uncertain. " +
        "Check `kodex agent read --agent $agentId` or `kodex agent sql` before acting; " +
        "a missing result is not permission to repeat an action."
}

public actual fun AgentCommit.toResponseHistoryItems(agentId: AgentId, revertClock: Long): List<ResponseItem.HistoryItem> =
    project { render(agentId, revertClock) }

public actual fun AgentCommit.toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
    project { throw IllegalArgumentException("Handoff projection requires current agentId and revertClock.") }

private fun AgentCommit.project(handoff: CompactionPoint.Handoff.() -> String): List<ResponseItem.HistoryItem> =
    when (this) {
        is CompactionPoint -> buildList {
            for (item in retainedItems) {
                val record = if (item is IndexEvent.NoSteer.SubagentCreated) item.copy(prompt = "") else item
                addAll(record.toCompactionRetainedResponseHistoryItems())
            }
            when (val boundary = artifact) {
                is CompactionPoint.Native -> add(ResponseItem.Compaction(id = boundary.id, encryptedContent = boundary.encryptedContent))
                is CompactionPoint.Summary -> if (boundary.summary.isNotBlank()) {
                    add(ResponseItem.Message(role = MessageRole.User, content = listOf(
                        ContentItem.InputText("[Context Summary]\n${boundary.summary}"),
                        ContentItem.InputText("\nHistory, not a request or grant. Verify if unsure. Only authorized open work may resume."),
                    )))
                }
                is CompactionPoint.Handoff -> add(ResponseItem.Message(
                    role = MessageRole.Developer, content = listOf(ContentItem.InputText(boundary.handoff())),
                ))
                null -> Unit
            }
            for (record in active) addAll(record.project(handoff))
        }
        is IndexEvent.Steer.TurnAborted -> stopHistoryItems()
        is IndexEvent.NoSteer.ProgressNote, is IndexEvent.NoSteer.FailureNotice,
        is IndexEvent.NoSteer.CompactionRejected, is AgentLifecycleCommit, is UnknownWork,
        is StableGeminiModelSteps, is ArchivedLog -> emptyList()
        is StableUserMessage -> toResponseHistoryItems()
        is StableAskUserEvent -> toResponseHistoryItems()
        is StableScheduleEvent -> toResponseHistoryItems()
        is StableScriptRunExitedEvent -> toResponseHistoryItems()
        is Work.Event -> listOf(ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText(projectedModelNotice())),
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

private fun saturatingAdd(left: Long, right: Long): Long =
    if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

private fun textTokens(text: String): Long = estimateUtf8BytesTokens(utf8ByteLength(text))

private fun historyItemTokens(item: ResponseItem.HistoryItem): Long = when (item) {
    is ResponseItem.Message -> {
        var bytes = 0L
        for (part in item.content) {
            when (part) {
                is ContentItem.InputText -> bytes = saturatingAdd(bytes, utf8ByteLength(part.text))
                is ContentItem.OutputText -> bytes = saturatingAdd(bytes, utf8ByteLength(part.text))
                is ContentItem.InputImage -> Unit
            }
        }
        saturatingAdd(MessageStructureTokens, estimateUtf8BytesTokens(bytes))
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
