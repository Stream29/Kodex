package io.github.stream29.kodex.agentstorage.postgres.migration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.*
import java.time.OffsetDateTime

internal data class OldRow(
    val id: Long,
    val type: String,
    val payload: JsonElement,
    val ordinal: Int,
    val createdAt: OffsetDateTime,
    val source: String? = null,
    val activeSwitch: Boolean = false,
)

internal data class Part(val row: OldRow, val commit: AgentCommit, val keepId: Boolean)

private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.contentOrNull
private fun JsonObject.obj(key: String) = get(key)?.takeUnless { it == JsonNull }?.jsonObject
private fun JsonObject.flag(key: String) = get(key)?.jsonPrimitive?.booleanOrNull == true

internal val CachedAgentCommitSerializer = AgentCommit.serializer()

private fun JsonObject.asCommit(type: String): AgentCommit =
    OpenAiJsonCodec.decodeFromJsonElement(CachedAgentCommitSerializer, JsonObject(this + ("type" to JsonPrimitive(type))))

// v17 column discriminators are not necessarily the polymorphic payload discriminators.
private fun leaf(type: String, data: JsonObject): AgentCommit = when (type) {
    "user_message" -> data.asCommit("IndexEvent.Steer.UserMessage")
    "agent_message" -> JsonObject(
        data +
            (if (data.text("author") == null) mapOf("author" to JsonPrimitive("agent")) else emptyMap()) +
            (if (data.text("recipient") == null) mapOf("recipient" to JsonPrimitive("parent")) else emptyMap()),
    ).asCommit("IndexEvent.Steer.AgentMessage")
    "event_ask_user" -> data.asCommit("IndexEvent.Steer.AskUserAnswered")
    "event_schedule" -> data.asCommit("IndexEvent.Steer.Schedule")
    "event_subagent_completed" -> data.asCommit("IndexEvent.Steer.SubagentCompleted")
    "event_subagent_ask" -> data.asCommit("IndexEvent.Steer.SubagentAsk")
    "event_subagent_created" -> data.asCommit("IndexEvent.NoSteer.SubagentCreated")
    "acp_plan_update" -> data.asCommit("IndexEvent.NoSteer.PlanUpdate")
    "developer_message" -> data.asCommit("IndexEvent.NoSteer.LegacyDeveloperMessage")
    "message_commit" -> data.asCommit(
        if (data.obj("compaction") == null) "IndexEvent.NoSteer.ProgressNote" else "IndexEvent.NoSteer.CompactionRejected",
    )
    "assistant_message_commentary" -> data.asCommit("AssistantMessage.Commentary")
    "assistant_message_final" -> if (data.getValue("content").jsonArray.isEmpty() && data.text("alert_kind") == null) {
        Completed.Success
    } else data.asCommit("AssistantMessage.Final")
    "event_terminal_exited" -> data.asCommit("Work.Event.TerminalExited")
    "tool_spawn_terminal" -> data.asCommit("Work.CompletedTool.SpawnTerminal")
    "tool_await_event" -> data.asCommit("Work.CompletedTool.AwaitEvent")
    "tool_patch" -> data.asCommit("Work.CompletedTool.Patch")
    "tool_read_media" -> data.asCommit("Work.CompletedTool.ReadMedia")
    "acp_tool_call" -> data.asCommit("Work.CompletedTool.AcpToolCall")
    "tool_invalid_call" -> data.asCommit("Work.CompletedTool.InvalidToolCall")
    "tool_server_search" -> data.asCommit("Work.CompletedTool.ServerToolSearch")
    "tool_hosted_web_search" -> data.asCommit("Work.CompletedTool.WebSearch")
    "tool_hosted_image_generation" -> data.asCommit("Work.CompletedTool.ImageGeneration")
    "plan_update" -> data.asCommit("Work.CompletedTool.LegacyPlanUpdate")
    "fallback_json_tool" -> if (data.text("call_id").isNullOrBlank() || data.text("name").isNullOrBlank() ||
        "arguments" !in data || "result" !in data
    ) ArchivedLog.LegacyToolArchive(data) else data.asCommit("Work.CompletedTool.FallbackJsonTool")
    "reasoning" -> data.asCommit("Work.Reasoning")
    "llm_request_meta_usage" -> data.asCommit("Log.ProviderRequest.Usage")
    "llm_request_meta_response" -> data.asCommit("Log.ProviderRequest.Response")
    "retry" -> data.asCommit("Log.Other.Retry")
    "responses_observation" -> data.asCommit("Log.Other.ResponsesObservation")
    "gemini_model_steps" -> data.asCommit("Log.Other.GeminiModelSteps")
    "resume" -> Resume(when (val reason = data.text("reason")) {
        null -> null
        "user_requested" -> ResumeReason.UserRequest
        "recovery_after_disconnect" -> ResumeReason.Recovery
        "execution_reconfigured", "subagent_completion_required" -> ResumeReason.Handoff
        else -> error("Unknown v17 resume reason: $reason")
    })
    else -> error("Unknown v17 commit type: $type")
}

private fun JsonObject.retainedItems(): List<CompactionRetainedItem> =
    get("retained_items")?.jsonArray.orEmpty().map {
        val item = it.jsonObject
        leaf(checkNotNull(item.text("type")), item) as CompactionRetainedItem
    }

private fun JsonObject.cursor(epoch: Long): Continuation {
    val cursor = getValue("cursor").jsonObject
    val kind = cursor.text("type")
    val watermark = if (kind == "acp") cursor.text("lastDispatchedCommitIndex")?.toInt()?.toLong()?.plus(1) else null
    if (text("revertClock")?.toLong() != epoch) return Continuation.Invalid("revert")
    val target = when (kind) {
        "acp" -> if (watermark == null || watermark <= 0 || cursor.text("externalSessionId").isNullOrBlank() ||
            cursor.text("clientConfigId").isNullOrBlank() || cursor.obj("cwd") == null
        ) return Continuation.Invalid("unusable_acp", watermark?.takeIf { it > 0 }) else "Continuation.Acp"
        "responses" -> if (cursor.text("providerId").isNullOrBlank() ||
            (cursor.text("turnState") == null && cursor.text("previousResponseId") == null)
        ) return Continuation.Invalid("unusable_responses") else "Continuation.Responses"
        "gemini_interactions" -> "Continuation.Gemini"
        else -> return Continuation.Invalid("unknown_cursor")
    }
    val fields = if (watermark == null) cursor else JsonObject(cursor + ("lastDispatchedCommitIndex" to JsonPrimitive(watermark)))
    return fields.asCommit(target) as Continuation
}

private val outputTypes = setOf(
    "assistant_message_commentary", "assistant_message_final", "reasoning", "acp_tool_call",
    "acp_plan_update", "tool_hosted_web_search", "tool_hosted_image_generation",
)

/** One instance per agent. Only the current group, effective cursor, plan and pending bit survive a fetch. */
internal class V17History(
    private val epoch: Long,
    private val position: (Long, Int) -> HistoryPosition,
) {
    private var active: Continuation? = null
    private var plan: JsonObject? = null
    private var pending = false

    private fun handoff(data: JsonObject, index: Long): CompactionPoint.Handoff {
        val through = data.obj("through")
        val target = through?.text("index")?.toLong()?.plus(1) ?: (index - 1)
        val end = position(target, through?.text("ordinal")?.toInt() ?: Int.MAX_VALUE)
        return CompactionPoint.Handoff(end.commitIndex, end.partIndex)
    }

    fun convert(index: Long, group: List<OldRow>): List<Part> {
        val parts = mutableListOf<Part>()
        val receipt = group.singleOrNull {
            it.type == "message_commit" && it.payload.jsonObject.obj("compaction")?.text("status") == "committed"
        }
        val command = receipt?.let { it.payload.jsonObject.getValue("compaction").jsonObject.getValue("command_id") }
        var sealedBy: OldRow? = null
        for (row in group) {
            fun emit(commit: AgentCommit, original: Boolean = true) {
                parts += Part(row, commit, original)
                when (commit) {
                    is Continuation -> active = commit.takeUnless { it is Continuation.Invalid }
                    is CompactionPoint -> active = null
                    is Completed -> sealedBy = row
                    is Snapshot.PendingTools -> pending = commit.items.isNotEmpty()
                    else -> Unit
                }
            }
            val data = row.payload
            when (row.type) {
                "unstable_snapshot" -> {
                    val items = data.jsonArray.map { JsonObject(it.jsonObject - "await_id") }
                    emit(buildJsonObject { put("items", JsonArray(items)) }.asCommit("Snapshot.PendingTools"))
                }
                "ask_user_snapshot" -> {
                    val entries = data.jsonArray.filter { it.jsonObject.obj("cancelled") == null }
                    emit(buildJsonObject { put("entries", JsonArray(entries)) }.asCommit("Snapshot.AskUser"))
                }
                "settings_snapshot" -> {
                    emit(data.jsonObject.asCommit("Snapshot.LlmSettings"))
                    data.jsonObject.obj("plan")?.let { next ->
                        if (next != plan) {
                            emit(buildJsonObject { put("arguments", next) }.asCommit("IndexEvent.NoSteer.PlanUpdate"), false)
                            plan = next
                        }
                    }
                }
                "continuation" -> emit(data.jsonObject.cursor(epoch))
                "continuation_invalid" -> emit(Continuation.Invalid(data.jsonObject.text("reason"), watermark()))
                "error", "agent_completed" -> {
                    val fields = data.jsonObject
                    if (row.type == "agent_completed" && fields.text("outcome") == "success") {
                        emit(Completed.Success)
                    } else {
                        require(row.type == "error" || fields.text("outcome") == "failure")
                        val failure = (fields.asCommit("Completed.Failure") as Completed.Failure).let {
                            it.copy(message = it.message ?: fields.text("reason"))
                        }
                        if (fields.flag("model_visible")) {
                            emit(IndexEvent.Steer.TurnAborted(checkNotNull(failure.abortReason), failure.message, failure.rawStopReason), false)
                        } else failure.detail?.takeIf(String::isNotBlank)?.let { emit(IndexEvent.NoSteer.FailureNotice(it), false) }
                        emit(failure)
                    }
                }
                "compaction_replay", "summary_compaction", "switch_boundary" -> {
                    val fields = data.jsonObject
                    val boundary = fields.obj("handoff")
                    val retained = fields.retainedItems()
                    val commandId = command?.jsonPrimitive?.content
                    when {
                        "encrypted_content" in fields -> {
                            val native = JsonObject(fields - "retained_items").asCommit("CompactionPoint.Native") as CompactionPoint.Native
                            emit(native.copy(retainedItems = retained, commandId = commandId))
                        }
                        row.type == "summary_compaction" -> emit(CompactionPoint.Summary(
                            fields.getValue("summary").jsonPrimitive.content, retained, commandId,
                        ))
                        boundary?.flag("readHistory") == true -> {
                            val point = handoff(boundary, index)
                            emit(if (retained.isEmpty()) point else CompactionPoint.Repaired(retained + point))
                        }
                        else -> {
                            val summary = fields.getValue("summary").jsonPrimitive.content
                            emit(CompactionPoint.Repaired(if (summary.isBlank()) retained else retained + CompactionPoint.Summary(summary)))
                        }
                    }
                }
                "switch_handoff" -> {
                    val fields = data.jsonObject
                    emit(ArchivedLog.SwitchEvidence(fields))
                    if (row.activeSwitch && fields.text("mode") == "Clip" && !fields.flag("selecting")) {
                        val point = handoff(fields, index)
                        val progress = fields["progress"]?.jsonArray.orEmpty().map { leaf("message_commit", it.jsonObject) }
                        emit(if (progress.isEmpty()) point else CompactionPoint.Pruned(progress + point), false)
                    }
                }
                "llm_request_meta_initialization", "llm_request_meta_compaction" -> {
                    val tokens = data.jsonObject.text("total_tokens")?.toLong() ?: 0L
                    if (tokens != 0L) emit(LlmRequestMeta.Usage(tokens))
                }
                else -> if (row !== receipt) emit(leaf(row.type, data.jsonObject))
            }
            if (active != null && (row.type in outputTypes || row.type == "error" && data.jsonObject.flag("model_visible"))) {
                emit(Continuation.Invalid("v17_output", watermark()), false)
            }
        }
        if (command != null) {
            val point = parts.indexOfFirst { it.commit is CompactionPoint && it.commit.commandId == command.jsonPrimitive.content }
            check(point >= 0) { "Missing compaction point for receipt at $index" }
            if (receipt.source != null) {
                val part = parts[point]
                check(part.row.source == null)
                parts[point] = part.copy(row = part.row.copy(source = receipt.source))
            }
        }
        sealedBy?.let {
            if (pending) parts += Part(it, Snapshot.PendingTools(emptyList()), false)
            pending = false
        }
        if (parts.isEmpty()) parts += Part(group.first(), ArchivedLog.MigrationMarker, true)
        return parts
    }

    private fun watermark() = (active as? Continuation.Acp)?.lastDispatchedCommitIndex
}
