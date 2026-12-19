package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.openai.ResponsesApiTool

/** Model-facing tool metadata and schema for `await_event`. */
public object AwaitEventTools {
    public const val Name: String = "await_event"

    public const val Description: String =
        "Use `await_event(message, timeout, event_ids?)` to suspend pending work until a mailbox notification, " +
            "any listed event, or timeout (including timed waits or delayed rechecks for external work or backoff). " +
            "Your own terminal, subagent, and asynchronous question notifications—as well as pure timeout waits—" +
            "need no `event_ids`. Add distinct event IDs for other targets, including cross-session events. " +
            "`timeout` is a positive integer in seconds; omit it only with explicit `event_ids`. " +
            "Never use `kodex event await` in a shell or `kodex schedule` for waiting or delayed triggers during an active turn. " +
            "If work is complete and only the user's next turn remains, end your response without calling `await_event`."

    public val spec: ResponsesApiTool =
        ResponsesApiTool(
            name = Name,
            description = Description,
            strict = false,
            parameters = AwaitEventParametersSchema,
        )
}
