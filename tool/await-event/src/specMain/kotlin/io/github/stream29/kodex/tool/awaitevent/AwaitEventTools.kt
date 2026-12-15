package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.openai.ResponsesApiTool

/** Model-facing tool metadata and schema for `await_event`. */
public object AwaitEventTools {
    public const val Name: String = "await_event"

    public const val Description: String =
        "Suspend until a mailbox event arrives, any listed event occurs, or the timeout expires. " +
            "Supply `event_ids`, `timeout` in seconds, or both. " +
            "If you are only waiting for the user's next turn, end your response without calling `await_event`."

    public val spec: ResponsesApiTool =
        ResponsesApiTool(
            name = Name,
            description = Description,
            strict = false,
            parameters = AwaitEventParametersSchema,
        )
}
