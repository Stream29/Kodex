package io.github.stream29.kodex.agentstate.tool

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.awaitevent.decodeAwaitEventArguments
import io.github.stream29.kodex.tool.plan.PlanTools
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import io.github.stream29.kodex.tool.spawnterminal.decodeSpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonElement

/**
 * Projects one Responses tool call into an ordered [PendingToolDraft] for the provider's P-track
 * batch. `await_event` calls produce an unanchored [PendingAwaitIntent] so durable storage anchors
 * deadlines against the authoritative database clock and allocates `await_id` under the write lock.
 */
public fun ResponseItem.ToolCall.toPendingToolDraft(): PendingToolDraft =
    when (this) {
        is ResponseItem.FunctionCall -> toPendingToolDraft()
        is ResponseItem.CustomToolCall -> PendingToolDraft.Ready(toPendingToolEvent())
        is ResponseItem.ClientToolSearchCall -> PendingToolDraft.Ready(toPendingToolEvent())
    }

private fun ResponseItem.FunctionCall.toPendingToolDraft(): PendingToolDraft {
    fun <Arguments> typed(
        deserializer: DeserializationStrategy<Arguments>,
        transform: (Arguments) -> PendingToolCall,
    ): PendingToolDraft {
        val decoded = try {
            OpenAiJsonCodec.decodeFromString(deserializer, arguments)
        } catch (failure: IllegalArgumentException) {
            return PendingToolDraft.Ready(invalidArguments(failure))
        }
        return PendingToolDraft.Ready(transform(decoded))
    }

    return when {
        namespace == null && name == SpawnTerminalTools.Name ->
            try {
                val decoded = decodeSpawnTerminalArguments(arguments)
                PendingToolDraft.Ready(PendingSpawnTerminal(callId, id, decoded))
            } catch (failure: IllegalArgumentException) {
                PendingToolDraft.Ready(invalidArguments(failure))
            }

        namespace == null && name == AwaitEventTools.Name ->
            try {
                val decoded = decodeAwaitEventArguments(arguments)
                PendingToolDraft.Await(
                    PendingAwaitIntent(
                        callId = callId,
                        itemId = id,
                        arguments = decoded,
                    ),
                )
            } catch (failure: IllegalArgumentException) {
                PendingToolDraft.Ready(invalidArguments(failure))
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

        else -> PendingToolDraft.Ready(invalid("Unknown or unsupported tool call: ${qualifiedName()}."))
    }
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

private fun ResponseItem.FunctionCall.invalidArguments(failure: IllegalArgumentException): PendingInvalidToolCall =
    invalid("Invalid JSON arguments for ${qualifiedName()}: ${openAiFailureSummary(failure)}")
