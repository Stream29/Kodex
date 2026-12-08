package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Duration
import kotlin.time.Instant

internal fun AcpCommitRecord.payload(): JsonObject? = try {
    AcpContractJson.parseToJsonElement(payloadJson) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun AcpCommitRecord.askEntries(): List<AcpAskUserEntry> = try {
    AcpContractJson.decodeFromString(AcpAskUserSnapshot.serializer(), payloadJson).entries
} catch (_: IllegalArgumentException) {
    // Serialization errors can include a verbatim payload excerpt with secret answers.
    error("Invalid ACP ask snapshot at commit $commitIndex")
}

internal fun AcpCommitRecord.projectIndexItem(turnDuration: Duration? = null): AcpHistoryItem {
    val payload = payload()
    val text = payload.text("text").orEmpty()
    return when (type) {
        AcpCommitType.UserMessage -> {
            val parts = payload.objects("parts")
            AcpHistoryItem.User(
                commitIndex, createdAt,
                if (parts.isEmpty()) text else parts.mapNotNull { it.text("text") }.joinToString("\n"),
                parts.count { it.text("type") == "image" },
            )
        }
        AcpCommitType.AssistantMessage -> AcpHistoryItem.Assistant(commitIndex, createdAt, text, turnDuration)
        AcpCommitType.Plan -> AcpHistoryItem.Plan(commitIndex, createdAt, payload.objects("entries").mapNotNull {
            it.text("content")?.let { content -> AcpPlanEntry(content, it.text("status")) }
        })
        AcpCommitType.Error -> AcpHistoryItem.Error(commitIndex, createdAt, payload.text("message") ?: "ACP session error")
        AcpCommitType.Stopped -> AcpHistoryItem.Stopped(commitIndex, createdAt, payload.text("reason") ?: "stopped")
        else -> error("Not a directly projected ACP index row: $type")
    }
}

internal fun AcpCommitRecord.stopReason(): String? = payload().text("stopReason")

internal fun AcpCommitRecord.projectWork(): AcpWorkItem {
    val payload = payload()
    return when (type) {
        AcpCommitType.Reasoning -> AcpReasoningItemImpl(
            commitIndex, createdAt,
            payload.text("text")?.takeIf { it.isNotBlank() } ?: payload.text("summary").orEmpty(),
        )
        AcpCommitType.ToolCall -> AcpToolItem(commitIndex, createdAt, projectToolAction(commitIndex, payload, createdAt))
        else -> error("Not ACP work: $type")
    }
}

internal class AcpReasoningItemImpl(
    override val commitIndex: Int,
    override val createdAt: Instant,
    override val text: String,
) : AcpReasoningItem {
    private val expansion = MutableStateFlow(false)
    private var active = true
    override val expanded = expansion.asStateFlow()
    override fun toggleExpanded() {
        if (active && text.isNotBlank()) expansion.value = !expansion.value
    }

    fun release() {
        active = false
        expansion.value = false
    }
}

private val toolDetailJson = Json { prettyPrint = true }
private val toolDetailKeys = listOf(
    "name", "toolName", "kind", "args", "rawInput", "command", "path", "locations", "content", "rawOutput", "output",
)

private fun projectToolAction(
    seq: Int, payload: JsonObject?, createdAt: Instant,
): AcpToolAction {
    val name = payload.text("name") ?: payload.text("toolName")
    val kind = payload.text("kind")
    val input = payload?.get("rawInput")?.takeUnless { it == JsonNull } ?: payload?.get("args")?.takeUnless { it == JsonNull }
    val inputObject = input as? JsonObject
    val location = payload.objects("locations").firstOrNull()
    val summary = (inputObject.text("command") ?: inputObject.text("cmd") ?: payload.text("command")
        ?: inputObject.text("path") ?: inputObject.text("filePath") ?: payload.text("path")
        ?: location.text("path")?.let { path -> location.text("line")?.let { "$path:$it" } ?: path }
        ?: (input as? JsonPrimitive)?.contentOrNull ?: input?.toString())
        ?.let { it.lineSequence().first().let { line -> if (line.length > 160) "${line.take(159)}…" else line } }
        ?.takeIf { it.isNotBlank() }
    val details = buildJsonObject {
        for (key in toolDetailKeys) {
            payload?.get(key)?.takeUnless { it == JsonNull }?.let { put(key, it) }
        }
    }
    return AcpToolAction(
        seq, payload.text("title") ?: name ?: kind ?: "Tool action", payload.text("status"),
        toolName = name, kind = kind, inputSummary = summary,
        detailJson = details.takeIf { it.isNotEmpty() }?.let { toolDetailJson.encodeToString(JsonObject.serializer(), it) },
        createdAt = createdAt,
    )
}

private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.objects(key: String): List<JsonObject> =
    (this?.get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
