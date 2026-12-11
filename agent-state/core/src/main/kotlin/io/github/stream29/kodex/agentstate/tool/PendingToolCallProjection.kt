package io.github.stream29.kodex.agentstate.tool

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.awaitevent.decodeAwaitEventArguments
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.tool.plan.PlanTools
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

/** Projects one Responses tool call into a pending record for the provider's P-track batch. */
public fun ResponseItem.ToolCall.toPendingToolEvent(timestamp: Instant): PendingToolCall =
    when (this) {
        is ResponseItem.FunctionCall -> toPendingToolEvent(timestamp)
        is ResponseItem.CustomToolCall -> toPendingToolEvent()
        is ResponseItem.ClientToolSearchCall -> toPendingToolEvent()
    }

private fun ResponseItem.FunctionCall.toPendingToolEvent(timestamp: Instant): PendingToolCall {
    fun <Arguments> typed(
        deserializer: DeserializationStrategy<Arguments>,
        transform: (Arguments) -> PendingToolCall,
    ): PendingToolCall {
        val decoded = try {
            OpenAiJsonCodec.decodeFromString(deserializer, arguments)
        } catch (failure: IllegalArgumentException) {
            return invalidArguments(failure)
        }
        return transform(decoded)
    }

    return when {
        namespace == null && name == UnifiedExecTools.ExecCommandName -> toPendingExecCommand()

        namespace == null && name == AwaitEventTools.Name ->
            try {
                val decoded = decodeAwaitEventArguments(arguments)
                PendingAwait(
                    callId = callId,
                    itemId = id,
                    arguments = decoded,
                    timeoutAt = decoded.timeoutAt(timestamp),
                )
            } catch (failure: IllegalArgumentException) {
                invalidArguments(failure)
            }

        namespace == null && name == ReadMediaTools.Name ->
            typed(ReadMediaToolArguments.serializer()) { arguments ->
                PendingReadMedia(
                    callId = callId,
                    itemId = id,
                    arguments = arguments,
                )
            }

        namespace == null && name == PlanTools.Name ->
            typed(UpdatePlanArgs.serializer()) { arguments ->
                PendingPlanUpdate(
                    callId = callId,
                    itemId = id,
                    arguments = arguments,
                )
            }

        namespace == null && name == "set_cwd" -> toPendingSetCwd()

        else -> invalid("Unknown or unsupported tool call: ${qualifiedName()}.")
    }
}

private fun ResponseItem.FunctionCall.toPendingSetCwd(): PendingToolCall = withArgumentsObject { input ->
    val rawCwd = (input["cwd"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return@withArgumentsObject invalid("Expected a string at $.cwd in the form <env_name>:<path>.")
    val unexpected = input.keys - "cwd"
    if (unexpected.isNotEmpty()) {
        return@withArgumentsObject invalid("Unexpected fields at $: ${unexpected.joinToString()}; only cwd is allowed.")
    }
    PendingSetCwd(callId = callId, itemId = id, rawCwd = rawCwd)
}

private fun ResponseItem.FunctionCall.toPendingExecCommand(): PendingToolCall = withArgumentsObject { input ->
    val rawName = input["name"] as? JsonPrimitive
    if (rawName?.isString != true || !rawName.content.isValidIntentName()) {
        return@withArgumentsObject invalid("Expected nonblank, single-line text at $.name.")
    }
    val command = try {
        OpenAiJsonCodec.decodeFromString(ExecCommandArguments.serializer(), arguments)
    } catch (failure: IllegalArgumentException) {
        return@withArgumentsObject invalidArguments(failure)
    }
    PendingCommandExecution(callId, id, PendingCommandExecutionAction.ExecCommand(command))
}

private fun ResponseItem.CustomToolCall.toPendingToolEvent(): PendingToolCall =
    if (namespace == null && name == ApplyPatchTools.Name) {
        try {
            PendingPatch(
                callId = callId,
                itemId = id,
                diff = input.parsePatch(),
            )
        } catch (failure: IllegalArgumentException) {
            PendingInvalidToolCall(
                callId = callId,
                itemId = id,
                invocation = PendingInvalidToolInvocation.Custom(
                    name = name,
                    namespace = namespace,
                    input = input,
                ),
                message = failure.message ?: "Invalid apply_patch input.",
            )
        }
    } else {
        PendingInvalidToolCall(
            callId = callId,
            itemId = id,
            invocation = PendingInvalidToolInvocation.Custom(
                name = name,
                namespace = namespace,
                input = input,
            ),
            message = "Unknown or unsupported custom tool call: ${namespace?.let { "$it.$name" } ?: name}.",
        )
    }

private fun ResponseItem.ClientToolSearchCall.toPendingToolEvent(): PendingToolCall =
    PendingInvalidToolCall(
        callId = callId,
        itemId = id,
        invocation = PendingInvalidToolInvocation.Function(
            name = "tool_search",
            namespace = null,
            arguments = OpenAiJsonCodec.encodeToString(JsonElement.serializer(), arguments),
        ),
        message = "Client tool_search is no longer supported.",
    )

private fun ResponseItem.FunctionCall.invalid(message: String): PendingInvalidToolCall =
    PendingInvalidToolCall(
        callId = callId,
        itemId = id,
        invocation = PendingInvalidToolInvocation.Function(
            name = name,
            namespace = namespace,
            arguments = arguments,
        ),
        message = message,
    )

private fun ResponseItem.FunctionCall.qualifiedName(): String =
    namespace?.let { "$it.$name" } ?: name

private fun ResponseItem.FunctionCall.withArgumentsObject(transform: (JsonObject) -> PendingToolCall): PendingToolCall {
    val input = try {
        OpenAiJsonCodec.parseToJsonElement(arguments)
    } catch (failure: IllegalArgumentException) {
        return invalidArguments(failure)
    }
    return if (input is JsonObject) transform(input)
    else invalid("Invalid JSON arguments for ${qualifiedName()}: expected an object at $, got ${input::class.simpleName}.")
}

private fun ResponseItem.FunctionCall.invalidArguments(failure: IllegalArgumentException): PendingInvalidToolCall =
    invalid("Invalid JSON arguments for ${qualifiedName()}: ${openAiFailureSummary(failure)}")
