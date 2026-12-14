package io.github.stream29.kodex.agentcontext.prefix

public actual fun renderSubagentCompletionRequiredPrompt(
    waitingAction: String,
    allowUserInput: Boolean,
): String {
    val waitTargets = if (allowUserInput) "terminal, subagent, or user input" else "terminal or subagent"
    return "Your turn ended, but you have not marked this subagent complete. Continue in the conversation's language. " +
        "When the task is done, call `kodex agent complete --success`, or " +
        "`kodex agent complete --failure --reason \"<reason>\"` if you could not finish. " +
        "Omit `--agent` to use your own invocation. If you still need to wait for a $waitTargets, " +
        "use $waitingAction instead."
}
