package io.github.stream29.kodex.agentcontext.prefix

public expect fun renderSubagentCompletionRequiredPrompt(
    waitingAction: String,
    allowUserInput: Boolean,
): String
