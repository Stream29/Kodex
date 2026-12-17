package io.github.stream29.kodex.agentcontext.prefix

public actual fun renderSubagentCompletionRequiredPrompt(
    waitingAction: String,
    allowUserInput: Boolean,
): String {
    val waitTargets = if (allowUserInput) "terminal, subagent, or user input" else "terminal or subagent"
    return "Your turn ended without a final response or a recorded result. Continue in the conversation's language. " +
        "When the task is done, send a final response or call `kodex agent complete --success`. Run " +
        "`kodex agent complete --failure --reason \"<reason>\"` if you could not finish. " +
        "Omit `--agent` to use your own invocation. If you still need to wait for a $waitTargets, " +
        "use $waitingAction instead."
}
