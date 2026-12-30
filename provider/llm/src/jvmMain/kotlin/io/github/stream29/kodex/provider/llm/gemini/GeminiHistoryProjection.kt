package io.github.stream29.kodex.provider.llm.gemini


import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.serialization.json.*

private const val LegacySpawnTerminalToolName = "spawn_terminal"
private const val SpawnScriptToolName = "spawn_script"
private val LegacyTerminalExitedType = JsonPrimitive("terminal_exited")

internal data class GeminiResponseProjection(
    val commits: List<AgentCommit>,
    val calls: List<ResponseItem.ToolCall>,
)

private fun JsonObject.readableOutput(invalid: (String) -> Nothing): List<ContentItem> {
    val content = this["content"] as? JsonArray ?: invalid("Missing model content.")
    if (content.isEmpty()) invalid("Empty model content.")
    return content.map { part ->
        val item = part as? JsonObject ?: invalid("Malformed model content.")
        when (val type = item.string("type")) {
            "text" -> ContentItem.OutputText(item.string("text") ?: invalid("Missing model text."))
            "image", "audio", "video", "document" ->
                ContentItem.OutputText("[Gemini $type output unavailable in readable history]")
            else -> invalid("Unsupported model content type.")
        }
    }.filterNot { it.text.isBlank() }
}

/** The client supplies only completed, ordered output steps. Nothing opaque goes into a public commit. */
internal fun projectGeminiResponse(
    steps: List<JsonObject>,
    scope: String,
    requiresAction: Boolean,
): GeminiResponseProjection {
    require(scope.isNotBlank() && steps.isNotEmpty()) { "Missing Gemini model steps or binding." }
    val messages = mutableListOf<List<ContentItem>>()
    val calls = linkedMapOf<String, ResponseItem.ToolCall>()
    for ((index, step) in steps.withIndex()) {
        fun invalid(detail: String): Nothing = error("Gemini output step $index: $detail")
        when (step.string("type")) {
            "thought" -> Unit
            "model_output" -> {
                val readable = step.readableOutput(::invalid)
                if (readable.isNotEmpty()) messages += readable
            }
            "function_call" -> {
                val id = step.string("id")?.takeIf(String::isNotBlank) ?: invalid("Missing function call ID.")
                val name = step.string("name")?.takeIf(String::isNotBlank) ?: invalid("Missing function name.")
                val args = step["arguments"] as? JsonObject ?: invalid("Function arguments must be an object.")
                val call = if (name == ApplyPatchTools.Name && args.keys == setOf("patch") && args.string("patch") != null) {
                    ResponseItem.CustomToolCall(callId = id, name = name, input = checkNotNull(args.string("patch")))
                } else {
                    ResponseItem.FunctionCall(callId = id, name = name, arguments = args.toString())
                }
                if (calls.put(id, call) != null) invalid("Duplicate function call ID.")
            }
            else -> invalid("Unsupported step type.")
        }
    }
    check(requiresAction == calls.isNotEmpty()) { "Gemini terminal status does not match its function calls." }
    return GeminiResponseProjection(
        commits = buildList {
            add(StableGeminiModelSteps(scope, steps, calls.keys.toList(), messages.size))
            messages.forEachIndexed { index, content ->
                val phase = if (!requiresAction && index == messages.lastIndex) MessagePhase.FinalAnswer
                    else MessagePhase.Commentary
                add(if (phase == MessagePhase.Commentary) AssistantMessage.Commentary(content) else AssistantMessage.Final(content, phase = phase))
            }
            if (!requiresAction && messages.isEmpty()) add(Completed.Success)
        },
        calls = calls.values.toList(),
    )
}

/**
 * Replay an effective window, or just the steps beyond a verified remote cursor. Bindings are
 * supplied by the caller; null deliberately excludes all private steps. Older stable tool pairs
 * have no response marker, so their contiguous segment supplies the call/result grouping.
 */
internal fun projectGeminiHistory(
    commits: List<IndexedAgentCommit>,
    scope: GeminiReplayScope?,
    after: HistoryPosition? = null,
): List<JsonObject> = GeminiHistoryProjection(commits, scope, after).project()

private class GeminiHistoryProjection(
    private val commits: List<IndexedAgentCommit>,
    private val scope: GeminiReplayScope?,
    private val after: HistoryPosition?,
) {
    private val steps = mutableListOf<JsonObject>()
    private val rounds = mutableMapOf<Int, Round>()
    private val nativeResultRows = mutableMapOf<Int, ToolPair>()
    private val legacy = mutableListOf<Pair<Int, ToolPair>>()
    private val notices = mutableListOf<Pair<Int, JsonObject>>()

    fun project(): List<JsonObject> {
        indexNativePairs()
        var readableMessages = 0
        var modelIndex = -1L
        var resultThrough = -1
        val sideEvents = mutableListOf<Pair<Int, AgentCommit>>()
        for ((position, row) in commits.withIndex()) {
            val commit = row.commit
            when {
                readableMessages > 0 -> {
                    if (commit !is AssistantMessage || row.commitIndex != modelIndex) {
                        reject(position, "Gemini model steps lack their readable messages.")
                    }
                    readableMessages--
                }
                commit is StableGeminiModelSteps -> {
                    flushLegacy()
                    val round = rounds.getValue(position)
                    val native = scope?.allows(commit.scope, row.position) == true &&
                        round.results.size == commit.callIds.size && !round.requiresReadableReplay
                    if (after != null && row.position <= after && !native &&
                        (row.commitIndex == after.commitIndex || round.results.values.any { commits[it.row].position > after })
                    ) reject(position, "Remote replay lacks a complete, matching Gemini tool round.")
                    if (native) {
                        commit.steps.forEach { emit(position, it) }
                    } else {
                        // A partial round cannot replay its signatures: the signed call sequence
                        // would no longer describe the visible steps.
                        var consumed = 0
                        for (step in commit.steps) when (step.string("type")) {
                            "model_output" -> {
                                if (step.readableOutput { reject(position, it) }.isEmpty()) continue
                                if (consumed >= commit.readableMessageCount) {
                                    reject(position, "Gemini output exceeds its readable message count.")
                                }
                                val messagePosition = position + 1 + consumed
                                val messageRow = commits.getOrNull(messagePosition)?.takeIf { it.commitIndex == row.commitIndex }
                                val assistant = messageRow?.commit as? AssistantMessage
                                    ?: reject(position, "Gemini model steps lack their readable messages.")
                                append(messagePosition, assistant)
                                consumed++
                            }
                            "function_call" -> round.results[step.string("id")]?.let { emit(position, it.call) }
                        }
                    }
                    modelIndex = row.commitIndex
                    // Older tool rounds can count a placeholder even without readable output.
                    readableMessages = commit.readableMessageCount
                    resultThrough = round.results.values.maxOfOrNull { it.row } ?: -1
                }
                position in nativeResultRows -> {
                    flushLegacy()
                    emit(position, nativeResultRows.getValue(position).result)
                    if (position == resultThrough) {
                        // Runtime notices may be recorded by a tool before its result arrives.
                        // They are readable history, but cannot interrupt the native tool batch.
                        for ((eventPosition, event) in sideEvents) append(eventPosition, event)
                        sideEvents.clear()
                    }
                }
                position < resultThrough -> sideEvents += position to commit
                else -> append(position, commit)
            }
        }
        if (readableMessages != 0) reject(commits.lastIndex, "Gemini model steps lack their readable messages.")
        flushLegacy()
        return steps
    }

    private fun indexNativePairs() {
        var openRound: Round? = null
        for ((position, row) in commits.withIndex()) {
            val commit = row.commit
            val callId = toolCallId(commit)
            if (commit is StableGeminiModelSteps) {
                val calls = commit.steps.filter { it.string("type") == "function_call" }
                val names = calls.associate { call ->
                    val id = call.string("id") ?: reject(position, "Missing persisted Gemini call ID.")
                    val name = call.string("name") ?: reject(position, "Missing persisted Gemini function name.")
                    id to name
                }
                val argumentsById = calls.associate { call ->
                    val id = call.string("id") ?: reject(position, "Missing persisted Gemini call ID.")
                    id to (call["arguments"] as? JsonObject)
                }
                if (names.keys.toList() != commit.callIds || names.size != calls.size || commit.readableMessageCount < 0) {
                    reject(position, "Inconsistent persisted Gemini response.")
                }
                openRound = Round(names, argumentsById)
                rounds[position] = openRound
            } else if (openRound != null && callId != null && callId in openRound.names) {
                val pair = toolPair(commit, position)
                    ?: reject(position, "Gemini function call lacks a readable tool result.")
                val recordedName = openRound.names.getValue(pair.id)
                val projectedName = pair.call.string("name")
                val legacySpawnRename = commit is StableSpawnTerminal &&
                    recordedName == LegacySpawnTerminalToolName &&
                    projectedName == SpawnScriptToolName
                if (recordedName != projectedName && !legacySpawnRename) {
                    reject(position, "Gemini function result has a different function name.")
                }
                if (legacySpawnRename ||
                    (commit is StableAwait && hasLegacyAwaitArgumentWire(openRound.argumentsById[pair.id], pair.call["arguments"] as? JsonObject))
                ) {
                    openRound.requiresReadableReplay = true
                }
                if (openRound.results.put(pair.id, pair) != null) reject(position, "Duplicate Gemini tool result.")
                nativeResultRows[position] = pair
            } else if (commit is CompactionPoint || commit is StableUserMessage || commit is IndexEvent.Steer.TurnAborted ||
                commit is AssistantMessage && commit.phase != MessagePhase.Commentary
            ) {
                openRound = null
            }
        }
    }

    private fun append(position: Int, commit: AgentCommit, retained: Boolean = false) {
        if (retained && commit is IndexEvent.NoSteer.ProgressNote) {
            val note = commit
            note.formatRetainedProgressNote()?.let {
                val step = userInput(listOf(text(it)))
                if (legacy.isEmpty()) emit(position, step) else notices += position to step
            }
            return
        }
        if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) return
        if (commit is UnknownWork) reject(position, "Unsupported unknown work item in Gemini history.")
        val pair = toolPair(commit, position)
        if (pair != null) {
            legacy += position to pair
            return
        }
        if (commit is StableReasoning) return
        if (commit is IndexEvent.NoSteer.SubagentCreated && legacy.isNotEmpty()) {
            val message = commit.toResponseHistoryItems().single() as ResponseItem.Message
            notices += position to message.native(position)
            return
        }
        flushLegacy()
        when (commit) {
            is CompactionPoint -> {
                val expanded = commit.expandWindow()
                if (expanded.ambiguous) reject(position, "Ambiguous legacy checkpoint boundaries.")
                for (item in expanded.history) appendRetained(position, item)
                when (val artifact = expanded.artifact) {
                    null -> Unit
                    is CompactionPoint.Handoff -> error("Render Handoff with the current agent before projection")
                    is CompactionPoint.Native -> if (after == null || commits[position].position > after) {
                        throw ReplayProjectionFailure(position, "Gemini cannot read an opaque Responses checkpoint.")
                    }
                    is CompactionPoint.Summary -> artifact.toResponseHistoryItems().forEach {
                        emit(position, (it as ResponseItem.Message).native(position))
                    }
                    is CompactionPoint.Pruned, is CompactionPoint.Repaired -> error("Unexpected unexpanded container")
                }
                for (item in expanded.active) append(position, item, retained = true)
            }
            is StableAgentMessage -> {
                val body = commit.content.joinToString("\n") {
                    (it as? AgentMessageInputContent.InputText)?.text
                        ?: "[Encrypted agent content unavailable]"
                }
                emit(position, userInput(listOf(text("[Agent message: ${commit.author} -> ${commit.recipient}]\n$body"))))
            }
            else -> for (item in commit.toResponseHistoryItems()) {
                if (item is ResponseItem.Message) emit(position, item.native(position))
                else reject(position, "Unsupported history item (${commit.commitType.wireName}).")
            }
        }
    }

    private fun appendRetained(position: Int, item: CompactionRetainedItem) {
        for (historyItem in item.toCompactionRetainedResponseHistoryItems()) {
            if (historyItem is ResponseItem.Message) emit(position, historyItem.native(position))
            else reject(position, "Unsupported retained history item.")
        }
    }

    private fun flushLegacy() {
        val ids = mutableSetOf<String>()
        for ((position, pair) in legacy) {
            if (!ids.add(pair.id)) reject(position, "Duplicate function call in a tool segment.")
            emit(position, pair.call)
        }
        for ((position, pair) in legacy) emit(position, pair.result)
        for ((position, notice) in notices) emit(position, notice)
        legacy.clear()
        notices.clear()
    }

    private fun emit(position: Int, step: JsonObject) {
        if (after == null || commits[position].position > after) steps += step
    }

    private class Round(
        val names: Map<String, String>,
        val argumentsById: Map<String, JsonObject?>,
    ) {
        val results = mutableMapOf<String, ToolPair>()
        var requiresReadableReplay: Boolean = false
    }
}

private fun hasLegacyAwaitArgumentWire(recorded: JsonObject?, projected: JsonObject?): Boolean {
    if (recorded == null || projected == null) return false
    val legacyEvents = recorded["events"] as? JsonArray
    if (legacyEvents != null && legacyEvents.any { (it as? JsonObject)?.get("type") == LegacyTerminalExitedType }) {
        return true
    }
    return recorded["event_ids"] != projected["event_ids"]
}

private data class ToolPair(
    val row: Int,
    val id: String,
    val call: JsonObject,
    val result: JsonObject,
)

private fun toolCallId(commit: AgentCommit): String? = when (commit) {
    // ACP records a readable external event, not a Gemini function call/result pair.
    is StableAcpToolCall -> null
    is AgentCommit.CompletedTool -> commit.callId
    is StableFallbackJsonTool -> commit.callId
    else -> null
}

private fun toolPair(commit: AgentCommit, position: Int): ToolPair? {
    val id = toolCallId(commit) ?: return null
    val items = commit.toResponseHistoryItems()
    val call = items.firstOrNull() as? ResponseItem.ToolCall ?: reject(position, "Missing function call.")
    val result = items.getOrNull(1) as? ResponseItem.ToolCallOutput ?: reject(position, "Missing function result.")
    if (id.isBlank() || items.size != 2 || call.callId != id || result.callId != id ||
        !(call is ResponseItem.FunctionCall && result is ResponseItem.FunctionCallOutput ||
            call is ResponseItem.CustomToolCall && result is ResponseItem.CustomToolCallOutput)
    ) reject(position, "Mismatched function call and result.")
    val (name, args) = when (call) {
        is ResponseItem.FunctionCall -> {
            if (call.namespace != null) reject(position, "Namespaced functions cannot be replayed by Gemini.")
            val objectArgs = runCatching { Json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull()
            val readableArgs = objectArgs ?: if (commit is StableInvalidToolCall) {
                buildJsonObject { put("invalid_arguments", call.arguments) }
            } else reject(position, "Function arguments are not an object.")
            call.name to readableArgs
        }
        is ResponseItem.CustomToolCall -> {
            if (call.namespace != null || call.name != ApplyPatchTools.Name) {
                reject(position, "Unsupported custom tool in Gemini history.")
            }
            call.name to buildJsonObject { put("patch", call.input) }
        }
        is ResponseItem.ClientToolSearchCall -> reject(position, "Gemini cannot replay tool search.")
    }
    if (name.isBlank()) reject(position, "Missing function name.")
    val output = when (result) {
        is ResponseItem.FunctionCallOutput -> result.output
        is ResponseItem.CustomToolCallOutput -> result.output
        is ResponseItem.ClientToolSearchOutput -> reject(position, "Gemini cannot replay tool search.")
        is ResponseItem.McpToolCallOutput -> reject(position, "Gemini cannot replay MCP tool output.")
    }
    return ToolPair(position, id, buildJsonObject {
        put("type", "function_call")
        put("id", id)
        put("name", name)
        put("arguments", args)
    }, GeminiInteractionsWire.functionResult(id, name, output.native()))
}

private fun FunctionCallOutputPayload.native(): List<JsonObject> = when (val value = body) {
    is FunctionCallOutputBody.Text -> listOf(text(value.text))
    is FunctionCallOutputBody.ContentItems -> value.items.map { item ->
        when (item) {
            is FunctionCallOutputContentItem.InputText -> text(item.text)
            is FunctionCallOutputContentItem.InputImage -> image(item.imageUrl)
            is FunctionCallOutputContentItem.EncryptedContent -> text("[Encrypted tool result unavailable]")
        }
    }.ifEmpty { listOf(text("[Empty tool result]")) }
}

private fun ResponseItem.Message.native(position: Int): JsonObject {
    val parts = content.map {
        when (it) {
            is ContentItem.InputText -> text(it.text)
            is ContentItem.OutputText -> text(it.text)
            is ContentItem.InputImage -> image(it.imageUrl)
        }
    }.ifEmpty { listOf(text("")) }
    return when (role) {
        MessageRole.User -> userInput(parts)
        MessageRole.Assistant -> GeminiInteractionsWire.modelOutput(parts)
        MessageRole.Developer -> userInput(listOf(text("[Historical developer message]")) + parts)
        MessageRole.Tool -> reject(position, "Unexpected tool-role message.")
    }
}

private fun image(url: String): JsonObject {
    val metadata = url.substringAfter("data:", "").substringBefore(',')
    val inline = metadata.endsWith(";base64") && ',' in url
    val native = if (inline) {
        GeminiInteractionsWire.inlineMedia(metadata.removeSuffix(";base64"), url.substringAfter(','))
    } else {
        // Stable external image URLs do not carry a verified MIME type.
        null
    }
    return native ?: text("[Historical image unavailable to Gemini]")
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun text(value: String): JsonObject = GeminiInteractionsWire.text(value)

private fun userInput(content: List<JsonObject>): JsonObject = GeminiInteractionsWire.userInput(content)

private fun reject(position: Int, detail: String): Nothing = throw ReplayProjectionFailure(position, detail)
