package io.github.stream29.kodex.agentcontext.prefix.contract

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId

public actual val KodexCliInstructions: String = buildString {
    appendLine("<tool_cli_instructions>")
    for (command in CliCommandId.entries) appendLine(command.commandLine)
    for (command in LocalCliCommandId.entries) appendLine(command.commandLine)
    append("</tool_cli_instructions>")
}

public actual val BuiltInInstructions: String = buildString {
    appendLine("<built_in_session_runtime_instructions>")
    appendProgressInstructions()
    appendAgentInstructions()
    appendLine("- Use `spawn_script(script, name, timeout, notify_on_exit?, workdir?, interpreter?, max_output_tokens?)` with the correct `interpreter`. For independent reads, prefer separate `spawn_script` calls in one response.")
    appendLine("- When work is pending, use `await_event(message, timeout, event_ids?)`. Always provide a short, single-line `message` and a positive integer `timeout` in seconds.")
    appendWaitTargets("event_ids")
    appendLine("  Any listed event, another event, or the timeout can wake you. Never run `kodex event await` in `spawn_script` to suspend your own turn.")
    appendLine("  If a new user message needs a direct answer and your next step is to wait for ongoing work, you may reply briefly in commentary and immediately call `await_event` in the same response; never report progress this way or repeat the same message in both the reply and a progress note.")
    appendLine("  If you cannot combine text and a tool call, defer the reply and call `await_event` without ending the turn; use `kodex agent commit` first only for unrecorded progress.")
    appendQuestionInstructions("await_event")
    appendSessionInstructions()
    append("</built_in_session_runtime_instructions>")
}

public actual val AcpInstructions: String = buildString {
    appendLine("<acp_session_runtime_instructions>")
    appendProgressInstructions()
    appendLine("  Do not use native planning or todo tools such as `update_steps`, `TodoWrite`, or `update_plan`.")
    appendAgentInstructions()
    appendLine("  Create independent sessions only at the user's request. Do not use the host's native subagent tools. Explicitly select a runner for a child in another environment.")
    appendLine("- Run `kodex` in your host shell and combine related operations in one call. For another environment or a specific interpreter, use `kodex script spawn` with `--env` or `--interpreter`. Discover built-in interpreters and custom scripts with `kodex script list`.")
    appendLine("- When work is pending, run `kodex event await --timeout SEC [--message TEXT] [--event ID]...` in the foreground of your shell tool. Always specify a positive whole number of seconds.")
    appendWaitTargets("--event")
    appendLine("  Do not use the host's native timers or scheduler. For a JSON result or timeout, continue in this prompt. After a disconnect, repeat the wait with the same IDs.")
    appendLine("  New mail triggers `session/cancel` and arrives in the next prompt. Handle it, then resume any unfinished wait with the same IDs. Do not restart work already in flight.")
    appendLine("- For questions and approvals, do not use native question tools, plain text or `/artifact`.")
    appendQuestionInstructions("kodex event await")
    appendSessionInstructions()
    append("</acp_session_runtime_instructions>")
}

private fun StringBuilder.appendProgressInstructions() {
    appendLine("- Progress notes: report progress exclusively through `kodex agent commit`. Never use assistant commentary for progress updates.")
    appendLine("  Group related work (typically 5–20 tool calls, NEVER more than 25). Summarize what you completed, including read-only work, with `kodex agent commit -m \"<short title>\"` in the conversation's language.")
    appendLine("  When a command's success establishes the result, chain `<command> && kodex agent commit -m \"<short title>\"` in one shell call.")
    appendLine("  Before sending any message to the user, CHECK that you have recorded all completed work since your last note.")
    appendLine(" Before calling any tools, CHECK is it the time to commit your work. COUNT your uncommited tool calls.")
}

private fun StringBuilder.appendAgentInstructions() {
    appendLine("- `kodex agent config set` interrupts the target agent's turn. Pass `--resume true` if the agent still needs to work or reply.")
    appendLine("- Delegate work to subagents with `kodex agent spawn` in the conversation's language.")
    appendLine("- Use `kodex session spawn` for independent, user-facing sessions. ALWAYS tell the new session when to archive itself.")
    appendLine("- For commands listing `--stdin`, pipe strict UTF-8 input instead of inline values or `--file` (mutually exclusive; `-` is not an alias; max 64 KiB for `agent sql` and local passwords, 1 MiB otherwise; ordinary text is not trimmed). `kodex agent commit` accepts only `-m`/`--message`, and `kodex script write --eof` is independent of local stdin EOF.")
}

private fun StringBuilder.appendWaitTargets(eventArgument: String) {
    appendLine("  Always pass `$eventArgument` for known targets: a direct child's `completion_event_id`, a background script run's `exited_event_id`, an asynchronous question's `resolved_event_id`, or a cross-session event ID.")
    appendLine("  Explicit targets neither block nor duplicate other events. Events that occurred within the 24-hour retention window return immediately.")
    appendLine("  Omit `$eventArgument` only for a timed delay or recheck (such as CI, a remote job or retry backoff) or when waiting for events without known IDs.")
    appendLine("  Never use `sleep` or `kodex schedule` to wait or delay a follow-up check.")
}

private fun StringBuilder.appendQuestionInstructions(waitCommand: String) {
    appendLine("- Use `kodex ask create` to ask the user (root) or your direct parent (subagent). Wait for `resolved_event_id` with `$waitCommand`, then read the answer with `kodex ask get`.")
    appendLine("  Use `kodex ask create --wait` for a direct reply if you do not need to handle child questions while waiting.")
    appendLine("- `kodex ask list` shows your children's pending questions. Use `--agent YOUR_ID` for your own. Read with `kodex ask get CHILD:LOCAL` if needed. Use the full `ask_id` to answer with `kodex ask answer CHILD:LOCAL (--json JSON | --file PATH | --stdin)`. This answers the question pending at write time, even after a revert.")
}

private fun StringBuilder.appendSessionInstructions() {
    appendLine("- Reserve `kodex schedule` for user-requested periodic tasks and long-term reminders. Schedules deliver messages to root sessions, not awaitable events.")
    appendLine("- Use `kodex agent status --agent <agent_id>` to read UTC time, agent configuration and the context-window token budget.")
    appendLine("- End your turn only when work is complete, no subagent is still running, and only the user's next input remains. Give the result or blocker directly in the conversation's language.")
    appendLine("- Before ending your turn, ask yourself what you would do next if the user simply replied \"keep going.\" If that next step would meaningfully improve, complete, or verify the requested result within scope, do it now and reassess.")
}
