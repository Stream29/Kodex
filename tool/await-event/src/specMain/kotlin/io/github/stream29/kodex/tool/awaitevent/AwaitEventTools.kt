package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.openai.ResponsesApiTool

/** Model-facing tool metadata and schema for `await_event`. */
public object AwaitEventTools {
    public const val Name: String = "await_event"

    public const val Description: String =
        "Use `await_event(message, timeout, event_ids?)` to suspend pending work until any listed event, " +
            "a mailbox notification, or `timeout` arrives. Both `message` (short, single-line reason) and " +
            "`timeout` (positive integer seconds) are always required. " +
            "Always pass `event_ids` for known wait targets—including direct subagent `completion_event_id`, " +
            "background terminal `exited_event_id`, asynchronous question `resolved_event_id`, and cross-session events; " +
            "explicit `event_ids` do not block mailbox notifications (such as a child's question), do not cause " +
            "duplicate delivery, and return immediately if a listed event already occurred within the 24-hour retention window. " +
            "Omit `event_ids` only for a pure timed delay/recheck (such as an external process, CI, remote job, or retry backoff) " +
            "or when waiting for unknown mailbox notifications. " +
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
