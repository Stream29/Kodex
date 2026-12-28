package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ToolIntentTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun List<ContentItem>.containsImageContent(): Boolean =
    any { it is ContentItem.InputImage }

internal fun FunctionCallOutputPayload.containsImageInput(): Boolean =
    (body as? FunctionCallOutputBody.ContentItems)?.items?.any {
        it is FunctionCallOutputContentItem.InputImage
    } == true

internal fun CallToolResult.containsImageInput(): Boolean =
    (structuredContent == null || structuredContent is JsonNull) &&
        content.any { element ->
            ((element as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image"
        }

internal fun ResponseItem.containsImageInput(): Boolean = when (this) {
    is ResponseItem.Message -> content.containsImageContent()
    is ResponseItem.FunctionCallOutput -> output.containsImageInput()
    is ResponseItem.CustomToolCallOutput -> output.containsImageInput()
    is ResponseItem.McpToolCallOutput -> output.containsImageInput()
    is ResponseItem.ImageGenerationCall -> result.isNotBlank()
    else -> false
}

internal fun Iterable<ResponseItem>.containsImageResponseInput(): Boolean =
    any { it.containsImageInput() }

internal fun ResponsesRequestInput.containsImageInput(): Boolean =
    input.containsImageResponseInput()

internal fun CompactionRetainedItem.containsImageRetainedInput(): Boolean = when (this) {
    is StableUserMessage -> content.containsImageContent()
    is AssistantMessage -> content.containsImageContent()
    is ToolIntentTitle,
    is IndexEvent.NoSteer.ProgressNote,
    is IndexEvent.NoSteer.SubagentCreated,
    is StableAskUserEvent,
    is StableScheduleEvent,
    is StableSubagentAskEvent,
    is StableSubagentCompletedEvent,
    -> false
}

internal fun Iterable<CompactionRetainedItem>.containsImageRetainedInput(): Boolean =
    any { it.containsImageRetainedInput() }

internal fun AgentCommit.containsImageInput(): Boolean = when (this) {
    is StableUserMessage -> content.containsImageContent()
    is AssistantMessage -> content.containsImageContent()
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> content.containsImageContent()
    is StableReadMedia -> result is StableReadMediaResult.Success
    is StableImageGenerationCall -> item.result.isNotBlank()
    is CompactionPoint.Pruned -> containsImageInExpanded(items)
    is CompactionPoint.Repaired -> containsImageInExpanded(items)
    is CompactionPoint -> retainedItems.containsImageRetainedInput()
    else -> false
}

private fun CompactionPoint.containsImageInExpanded(items: List<AgentCommit>): Boolean {
    val window = expandWindow()
    return if (window.ambiguous) {
        items.containsImageCommitInput()
    } else {
        window.history.containsImageRetainedInput() ||
            window.artifact?.containsImageInput() == true ||
            window.active.containsImageCommitInput()
    }
}

internal fun Iterable<AgentCommit>.containsImageCommitInput(): Boolean =
    any { it.containsImageInput() }

internal fun Iterable<ReplaySlot>.containsImageSlotInput(): Boolean =
    any { it.item.containsImageInput() }

internal fun Iterable<IndexedAgentCommit>.containsImageRowInput(): Boolean =
    any { it.commit.containsImageInput() }
