package io.github.stream29.kodex.agentcontext.prefix

public actual fun renderSubagentCompletionRequiredPrompt(isAcp: Boolean): String {
    val waiting = if (isAcp) "`kodex event await` or `kodex ask`" else "`await_event`"
    return "Your turn ended, but you have not marked this subagent complete. Continue in the conversation's language. " +
        "When the task is done, call `kodex agent complete --success`, or " +
        "`kodex agent complete --failure --reason \"<reason>\"` if you could not finish. " +
        "Omit `--agent` to use your own invocation. If you still need to wait for a terminal, subagent, " +
        "or user input, use $waiting instead."
}
