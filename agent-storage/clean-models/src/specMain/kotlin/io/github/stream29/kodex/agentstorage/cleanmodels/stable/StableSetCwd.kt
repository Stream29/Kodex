package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Strongly typed completed built-in `set_cwd` tool call. */
@Serializable
@SerialName("set_cwd_tool_event")
public data class StableSetCwd(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val target: SetCwdWorkspace? = null,
    public val result: StableSetCwdResult,
    public val legacy: Boolean = false,
) : WorkCommit, AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(
                    ContentItem.OutputText(
                        when (val outcome = result) {
                            is StableSetCwdResult.Success ->
                                "set_cwd history: Changed working directory."
                            is StableSetCwdResult.Failure ->
                                "set_cwd history: ${outcome.failure?.description ?: outcome.message ?: "Working directory change failed."}"
                        },
                    ),
                ),
            ),
        )
}

/** Structured outcome of a completed `set_cwd` tool call. */
@Serializable
public sealed interface StableSetCwdResult {
    @Serializable
    @SerialName("success")
    public data class Success(
        public val previous: SetCwdWorkspace? = null,
        public val updated: SetCwdWorkspace? = null,
    ) : StableSetCwdResult

    @Serializable
    @SerialName("failure")
    public data class Failure(
        public val failure: SetCwdFailure? = null,
        public val message: String? = null,
    ) : StableSetCwdResult
}
