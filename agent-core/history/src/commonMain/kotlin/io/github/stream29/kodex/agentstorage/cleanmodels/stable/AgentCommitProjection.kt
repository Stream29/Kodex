package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

private val todoSerializer = ListSerializer(PlanItemArg.serializer())
private const val ProgressByteLimit = 64 * 1024

public actual fun parseCommitTodo(source: String): List<PlanItemArg> {
    require(source.encodeToByteArray().size <= ProgressByteLimit) { "Todo must not exceed 64 KiB in UTF-8." }
    require(source.none { it < ' ' && it != '\r' && it != '\n' && it != '\t' }) { "Invalid control character in todo JSON." }
    val root = try {
        Json.parseToJsonElement(source)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Todo must be valid JSON representing an array of step/status objects.")
    }
    val array = root as? JsonArray
        ?: throw IllegalArgumentException("Todo must be a JSON array of step/status objects.")
    val items = array.mapIndexed { index, element ->
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("todo[$index] must be a JSON object with string fields step and status.")
        for (key in obj.keys) {
            if (key != "step" && key != "status") {
                throw IllegalArgumentException("todo[$index]: unknown field '$key'; only step and status are allowed.")
            }
        }
        val stepPrimitive = obj["step"] as? JsonPrimitive
        if (stepPrimitive == null || !stepPrimitive.isString) {
            throw IllegalArgumentException("todo[$index].step must be a string.")
        }
        val statusPrimitive = obj["status"] as? JsonPrimitive
        if (statusPrimitive == null || !statusPrimitive.isString) {
            throw IllegalArgumentException("todo[$index].status must be a string (pending, in_progress or completed).")
        }
        val status = when (statusPrimitive.content) {
            "pending" -> StepStatus.Pending
            "in_progress" -> StepStatus.InProgress
            "completed" -> StepStatus.Completed
            else -> throw IllegalArgumentException("todo[$index].status must be pending, in_progress or completed.")
        }
        PlanItemArg(step = stepPrimitive.content, status = status)
    }
    todoProblem(items, acpNative = false)?.let { throw IllegalArgumentException(it) }
    return items
}

private fun todoProblem(todo: List<PlanItemArg>, acpNative: Boolean): String? {
    var inProgress = false
    for ((index, item) in todo.withIndex()) {
        if (item.step.isBlank() || '\u0000' in item.step) return "todo[$index].step must not be blank or contain NUL."
        if (!acpNative && item.status == StepStatus.InProgress) {
            if (inProgress) return "todo[$index].status: only one step can be in_progress."
            inProgress = true
        }
    }
    return null
}

public actual fun progressNoteProblem(message: String, todo: List<PlanItemArg>?, acpNative: Boolean): String? {
    if (message.isBlank()) return "Commit message must not be blank."
    if ('\u0000' in message) return "Commit message must not contain NUL."
    if (message.encodeToByteArray().size > ProgressByteLimit) return "Commit message must not exceed 64 KiB in UTF-8."
    if (todo == null) return null
    todoProblem(todo, acpNative)?.let { return it }
    if (Json.encodeToString(todoSerializer, todo).encodeToByteArray().size > ProgressByteLimit) {
        return "Todo must not exceed 64 KiB in UTF-8."
    }
    return null
}

public actual fun IndexEvent.NoSteer.ProgressNote.formatRetainedProgressNote(): String? {
    if (systemNotice) return null
    return buildString {
        append("[Progress Note] ").append(message)
        val steps = todo ?: return@buildString
        append("\n[Todo]")
        if (steps.isEmpty()) append(" Cleared")
        for (item in steps) {
            val status = Json.encodeToJsonElement(StepStatus.serializer(), item.status).jsonPrimitive.content
            append("\n- [").append(status).append("] ").append(item.step)
        }
    }
}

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
        is StablePlanUpdate -> toResponseHistoryItems()
        is IndexEvent.NoSteer.PlanUpdate -> toResponseHistoryItems()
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
