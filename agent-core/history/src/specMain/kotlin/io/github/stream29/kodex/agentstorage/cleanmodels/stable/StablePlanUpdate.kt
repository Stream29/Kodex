package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Stable completed built-in `update_plan` interaction.
 * Retained only for replay of historical pairs.
 */
@Serializable
@SerialName("Work.CompletedTool.LegacyPlanUpdate")
public data class StablePlanUpdate(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val arguments: UpdatePlanArgs,
    public val result: StablePlanUpdateResult = StablePlanUpdateResult.Success,
) : CompactionRetainedItem, AgentCommit.CompletedTool {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = "update_plan",
                serializer = UpdatePlanArgs.serializer(),
                arguments = arguments,
            ),
            when (val outcome = result) {
                StablePlanUpdateResult.Success ->
                    stableTextOutput(
                        callId = callId,
                        text = "Plan updated",
                        success = true,
                    )
                is StablePlanUpdateResult.Failure ->
                    stableTextOutput(
                        callId = callId,
                        text = outcome.message,
                        success = false,
                    )
            },
        )
}

/** Outcome of a built-in `update_plan` call. */
@Serializable
public sealed interface StablePlanUpdateResult {
    @Serializable
    @SerialName("success")
    public data object Success : StablePlanUpdateResult

    @Serializable
    @SerialName("failure")
    public data class Failure(
        public val message: String,
    ) : StablePlanUpdateResult
}
