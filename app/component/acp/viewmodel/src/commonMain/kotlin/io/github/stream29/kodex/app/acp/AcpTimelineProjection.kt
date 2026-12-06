package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal fun projectAcpTimeline(records: List<AcpRecord>): List<AcpTimelineItem> = buildList {
    val actions = mutableListOf<AcpToolAction>()
    var previousAt: Instant? = null
    var turnStartedAt: Instant? = null

    fun flushTools() {
        val first = actions.firstOrNull() ?: return
        add(AcpTimelineItem.ToolGroup(first.seq, actions.toList(), first.createdAt, first.elapsedLabel))
        actions.clear()
    }

    for (record in records) {
        val (seq, type, createdAt) = record
        when (type) {
            AcpEventType.UsageUpdate, AcpEventType.SessionInfoUpdate, AcpEventType.ConfigOptionUpdate,
            AcpEventType.AvailableCommandsUpdate -> continue
            else -> Unit
        }
        val elapsedLabel = previousAt?.let { "+${(createdAt - it).formatAcpDuration()}" }
        previousAt = createdAt
        val payload = try {
            AcpContractJson.parseToJsonElement(record.payloadJson) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        if (type == AcpEventType.ToolCall) {
            actions += projectToolAction(seq, payload, createdAt, elapsedLabel)
            continue
        }
        flushTools()
        val text = payload.text("text").orEmpty()
        when (type) {
            AcpEventType.UserMessage -> {
                turnStartedAt = createdAt
                val parts = payload.objects("parts")
                add(AcpTimelineItem.User(
                    seq,
                    if (parts.isEmpty()) text else parts.mapNotNull { it.text("text") }.joinToString("\n"),
                    parts.count { it.text("type") == "image" },
                    createdAt, elapsedLabel,
                ))
            }
            AcpEventType.AgentMessage -> add(AcpTimelineItem.Assistant(seq, text, createdAt, elapsedLabel))
            AcpEventType.AgentThought -> add(AcpTimelineItem.Thought(seq, text, createdAt, elapsedLabel))
            AcpEventType.Plan -> add(AcpTimelineItem.Plan(seq, payload.objects("entries").mapNotNull {
                it.text("content")?.let { content -> AcpPlanEntry(content, it.text("status")) }
            }, createdAt, elapsedLabel))
            AcpEventType.Error -> add(AcpTimelineItem.Error(
                seq, payload.text("message") ?: "ACP session error", createdAt, elapsedLabel,
            ))
            AcpEventType.TurnFinished -> {
                val stopReason = payload.text("stopReason")
                val startedAt = turnStartedAt
                val label = when {
                    stopReason == "cancelled" -> "Cancelled"
                    startedAt == null -> "Turn finished"
                    else -> "Worked for ${(createdAt - startedAt).formatAcpDuration()}"
                }
                add(AcpTimelineItem.TurnDivider(seq, label, stopReason, createdAt))
                turnStartedAt = null
            }
        }
    }
    flushTools()
}

// Match built-in Web history: milliseconds below one second, tenths below a minute,
// and whole seconds in longer durations.
private fun Duration.formatAcpDuration(): String {
    if (!isFinite() || isNegative()) return "0s"
    val millis = inWholeMilliseconds
    val roundedMillis = millis + if (inWholeMicroseconds % 1_000 >= 500) 1 else 0
    return when {
        roundedMillis == 0L -> "0s"
        roundedMillis < 1_000 -> roundedMillis.milliseconds.toString()
        millis < 60_000 -> {
            val tenths = (millis / 100.0).roundToLong()
            val fraction = tenths % 10
            if (fraction == 0L) "${tenths / 10}s" else "${tenths / 10}.${fraction}s"
        }
        else -> {
            val seconds = (millis / 1_000.0).roundToLong()
            val hours = seconds / 3_600
            val minutes = seconds / 60 % 60
            buildString {
                if (hours > 0) append("${hours}h ")
                append("${minutes}m")
                if (seconds % 60 > 0) append(" ${seconds % 60}s")
            }
        }
    }
}

private val toolDetailJson = Json { prettyPrint = true }
private val toolDetailKeys = listOf(
    "name", "toolName", "kind", "args", "rawInput", "command", "path", "locations", "content", "rawOutput", "output",
)

private fun projectToolAction(
    seq: Int, payload: JsonObject?, createdAt: Instant, elapsedLabel: String?,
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
        createdAt = createdAt, elapsedLabel = elapsedLabel,
    )
}

private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.objects(key: String): List<JsonObject> =
    (this?.get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
