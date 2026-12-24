package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.openai.ResponsesApiTool

/** Model-facing tool metadata and schema for `await_event`. */
public object AwaitEventTools {
    public const val Name: String = "await_event"

    public const val Description: String =
        "Use `await_event(message, timeout, event_ids?)` to suspend pending work until any listed or other event " +
            "or `timeout` arrives. Both `message` (short, single-line reason) and " +
            "`timeout` (positive integer seconds) are always required. " +
            "Always pass `event_ids` for known wait targets—including direct subagent `completion_event_id`, " +
            "background terminal `exited_event_id`, asynchronous question `resolved_event_id`, and cross-session events; " +
            "explicit `event_ids` do not block other events (such as a user input). " +
            "Omit `event_ids` for a pure timed delay/recheck. " +
            "Never use `kodex event await` in a shell or `kodex schedule` for timed await."

    public val spec: ResponsesApiTool =
        ResponsesApiTool(
            name = Name,
            description = Description,
            strict = false,
            parameters = AwaitEventParametersSchema,
        )
}
