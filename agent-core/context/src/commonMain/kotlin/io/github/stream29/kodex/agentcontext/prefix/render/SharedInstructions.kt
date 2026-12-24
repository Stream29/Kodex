package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.cli.contract.LocalCliCommandId
import io.github.stream29.kodex.cli.contract.remoteCliCommands

internal val KodexCliInstructions: String = buildString {
    appendLine("<tool_cli_instructions>")
    for (command in remoteCliCommands) appendLine(command.commandLine)
    for (command in LocalCliCommandId.entries) appendLine(command.commandLine)
    append("</tool_cli_instructions>")
}

internal fun StringBuilder.appendProgressInstructions() {
    appendLine("- Progress notes: report progress exclusively through `kodex agent commit`. Never use assistant commentary for progress updates.")
    appendLine("  Group related work (typically 5–20 tool calls, NEVER more than 25). Summarize what you completed, including read-only work, with `kodex agent commit -m \"<short title>\"` in the conversation's language.")
    appendLine("  When a command's success establishes the result, chain `<command> && kodex agent commit -m \"<short title>\"` in one shell call.")
    appendLine("  Before sending any message to the user, CHECK that you have recorded all completed work since your last note.")
    appendLine(" Before calling any tools, CHECK is it the time to commit your work. COUNT your uncommited tool calls.")
}

internal fun StringBuilder.appendAgentInstructions() {
    appendLine("- `kodex agent config set` interrupts the target agent's turn. Pass `--resume true` if the agent still needs to work or reply.")
    appendLine("- Delegate work to subagents with `kodex agent spawn` in the conversation's language.")
    appendLine("- Use `kodex session spawn` for independent, user-facing sessions. ALWAYS tell the new session when to archive itself.")
}

internal fun StringBuilder.appendWaitTargets(eventArgument: String) {
    appendLine("  Always pass `$eventArgument` for known targets: a direct child's `completion_event_id`, a background terminal's `exited_event_id`, an asynchronous question's `resolved_event_id`, or a cross-session event ID.")
    appendLine("  Explicit targets neither block nor duplicate mailbox notifications. Events that occurred within the 24-hour retention window return immediately.")
    appendLine("  Omit `$eventArgument` only for a timed delay or recheck (such as CI, a remote job or retry backoff) or when waiting for unknown mailbox notifications.")
    appendLine("  Never use `sleep` or `kodex schedule` to wait or delay a follow-up check.")
}

internal fun StringBuilder.appendQuestionInstructions(waitCommand: String) {
    appendLine("- Use `kodex ask create` to ask the user (root) or your direct parent (subagent). Wait for `resolved_event_id` with `$waitCommand`, then read the answer with `kodex ask get`.")
    appendLine("  Use `kodex ask create --wait` for a direct reply if you do not need to handle child questions while waiting.")
    appendLine("- `kodex ask list` shows your children's pending questions. Use `--agent YOUR_ID` for your own. Read with `kodex ask get CHILD:LOCAL` if needed. Use the full `ask_id` to answer with `kodex ask answer CHILD:LOCAL (--json JSON | --file PATH)`. This answers the question pending at write time, even after a revert.")
}

internal fun StringBuilder.appendSessionInstructions() {
    appendLine("- Reserve `kodex schedule` for user-requested periodic tasks and long-term reminders. Schedules deliver messages to root sessions, not awaitable events.")
    appendLine("- Use `kodex agent status --agent <agent_id>` to read UTC time, agent configuration and the context-window token budget.")
    appendLine("- End your turn only when work is complete and only the user's next input remains. Give the result or blocker directly in the conversation's language.")
    appendLine("- Before ending your turn, ask yourself what you would do next if the user simply replied \"keep going.\" If that next step would meaningfully improve, complete, or verify the requested result within scope, do it now and reassess.")
}

// Keep mutable session titles out of ACP's connection-scoped prompt.
internal fun AgentSessionMeta.renderIdentity(): String {
    val parentId = agentPath.lastOrNull()
        ?: return "You are Session #$agentId, working directly with the user."
    return "You are subagent #$agentId, delegated by parent agent #$parentId. " +
        "Your agent hierarchy (root to you) is ${agentPath.joinToString(" → ")} → $agentId. " +
        "Work from the task you received and match its language. " +
        "A final response records success and notifies the parent. " +
        "If blocked or unable to finish, run `kodex agent throw --message` to end this execution as failed. Whether success or failure, your completion will automatically notify your parent, don't notify manually."
}
