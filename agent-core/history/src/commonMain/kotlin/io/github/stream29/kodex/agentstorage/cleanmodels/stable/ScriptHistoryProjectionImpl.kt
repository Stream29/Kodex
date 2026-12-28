package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

private val TerminalExitedType = JsonPrimitive("terminal_exited")
private val ScriptRunExitedType = JsonPrimitive("script_run_exited")
private val KnownTerminalExitStatuses = setOf("exited", "killed", "disconnected")
private val JsonIntegerPattern = Regex("-?(0|[1-9][0-9]*)")

internal actual fun projectSpawnTerminalArgumentsJson(arguments: SpawnTerminalArguments): JsonObject {
    val encoded = StableToolJson.encodeToJsonElement(SpawnTerminalArguments.serializer(), arguments).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "cmd" -> put("script", value)
                "shell" -> put("interpreter", value)
                else -> put(key, value)
            }
        }
    }
}

internal actual fun projectSpawnTerminalOutputJson(output: SpawnTerminalOutput): JsonObject {
    val encoded = StableToolJson.encodeToJsonElement(SpawnTerminalOutput.serializer(), output).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "terminal_id" -> put("run_id", value)
                "shell" -> put("interpreter", value)
                "exited_event_id" -> put("exited_event_id", value.projectEventIdPrimitive())
                else -> put(key, value)
            }
        }
    }
}

internal actual fun projectAwaitEventArgumentsJson(arguments: AwaitEventArguments): JsonObject {
    val encoded = StableToolJson.encodeToJsonElement(AwaitEventArguments.serializer(), arguments).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "event_ids" -> put("event_ids", value.projectEventIdArray())
                "events" -> put("events", value.projectLegacyTerminalArray())
                else -> put(key, value)
            }
        }
    }
}

internal actual fun projectAwaitEventOutputJson(output: AwaitEventOutput): JsonObject {
    val encoded = StableToolJson.encodeToJsonElement(AwaitEventOutput.serializer(), output).jsonObject
    val rawEventId = (encoded["event_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "event_id" -> put("event_id", value.projectEventIdPrimitive())
                "event_ids" -> put("event_ids", value.projectEventIdArray())
                "triggered" -> put("triggered", value.projectLegacyTerminalArray())
                "payload" -> put("payload", projectAwaitEventPayload(rawEventId, value))
                else -> put(key, value)
            }
        }
    }
}

internal actual fun StableScriptRunExitedEvent.projectedModelNotice(): String {
    val id = terminalId?.value ?: "#$sessionId"
    val outcome = when (status) {
        StableScriptRunExitedEvent.Status.Exited -> "exited with code $exitCode"
        StableScriptRunExitedEvent.Status.Killed -> "was killed"
        StableScriptRunExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
    }
    return "Script Run $id ($name) $outcome: $command"
}

internal actual fun Work.Event.projectedModelNotice(): String = when (this) {
    is Work.Event.AwaitTimedOut -> buildString {
        append("Event wait timed out")
        if (eventIds.isNotEmpty()) append(" for ").append(eventIds.joinToString { publicScriptEventId(it) })
        message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
    }

    is Work.Event.DynamicEventObserved -> projectObservedNotice(eventId, notice, payload)
}

private fun JsonElement.projectEventIdPrimitive(): JsonElement =
    if (this is JsonPrimitive && isString) JsonPrimitive(publicScriptEventId(content)) else this

private fun JsonElement.projectEventIdArray(): JsonElement =
    if (this is JsonArray) JsonArray(map { it.projectEventIdPrimitive() }) else this

private fun JsonElement.projectLegacyTerminalArray(): JsonElement =
    if (this is JsonArray) {
        JsonArray(
            map { item ->
                if (item is JsonObject) projectLegacyTerminalEntry(item) else item
            },
        )
    } else this

private fun projectLegacyTerminalEntry(entry: JsonObject): JsonObject {
    if (entry["type"] != TerminalExitedType) return entry
    if ("terminal_id" in entry && "run_id" in entry) return entry
    return buildJsonObject {
        for ((key, value) in entry) {
            when (key) {
                "type" -> put("type", ScriptRunExitedType)
                "terminal_id" -> put("run_id", value)
                else -> put(key, value)
            }
        }
    }
}

private fun scriptExitRefOrNull(eventId: String?): String? {
    if (eventId == null) return null
    val publicId = publicScriptEventId(eventId)
    if (!publicId.startsWith("script:") || !publicId.endsWith(":exited")) return null
    val rawRef = publicId.removePrefix("script:").removeSuffix(":exited")
    return rawRef.takeIf(ScriptRunRef::isValid)
}

private fun exitBodyObjectOrNull(payload: JsonElement?, expectedRef: String): JsonObject? {
    val obj = payload as? JsonObject ?: return null
    val candidate = if ("type" in obj) obj else obj["body"] as? JsonObject ?: return null
    if (candidate["type"] != TerminalExitedType) return null
    val terminalId = candidate["terminal_id"] as? JsonPrimitive ?: return null
    if (!terminalId.isString || terminalId.content != expectedRef) return null
    return candidate
}

private fun projectAwaitEventPayload(rawEventId: String?, payload: JsonElement): JsonElement {
    val expectedRef = scriptExitRefOrNull(rawEventId) ?: return payload
    val obj = payload as? JsonObject ?: return payload
    val candidate = exitBodyObjectOrNull(obj, expectedRef) ?: return payload
    if ("run_id" in candidate || ("command" in candidate && "script" in candidate)) return payload
    val projected = buildJsonObject {
        for ((key, value) in candidate) {
            when (key) {
                "type" -> put("type", ScriptRunExitedType)
                "terminal_id" -> put("run_id", value)
                "command" -> put("script", value)
                else -> put(key, value)
            }
        }
    }
    return if (candidate === obj) projected else buildJsonObject {
        for ((key, value) in obj) {
            if (key == "body") put("body", projected) else put(key, value)
        }
    }
}

private fun projectObservedNotice(eventId: String, notice: String, payload: JsonElement?): String {
    val expectedRef = scriptExitRefOrNull(eventId) ?: return notice
    val publicId = publicScriptEventId(eventId)
    val prefix = "[$eventId] "
    if (!notice.startsWith(prefix)) return notice
    val detail = notice.removePrefix(prefix)
    val projectedDetail = projectObservedTerminalExitDetail(payload, expectedRef, detail)
    return "[$publicId] $projectedDetail"
}

private fun projectObservedTerminalExitDetail(payload: JsonElement?, expectedRef: String, detail: String): String {
    val candidate = exitBodyObjectOrNull(payload, expectedRef) ?: return detail
    val name = (candidate["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return detail
    val status = (candidate["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it in KnownTerminalExitStatuses } ?: return detail
    val exitCode = when (val element = candidate["exit_code"]) {
        null, JsonNull -> null
        else -> element.jsonIntOrNull() ?: return detail
    }
    val suffix = exitCode?.let { " with code $it" }.orEmpty()
    val legacyDetail = "Terminal $name $status$suffix"
    return if (detail == legacyDetail) "Script Run $name $status$suffix" else detail
}

private fun JsonElement.jsonIntOrNull(): Int? =
    (this as? JsonPrimitive)?.takeIf { !it.isString && JsonIntegerPattern.matches(content) }?.content?.toIntOrNull()
