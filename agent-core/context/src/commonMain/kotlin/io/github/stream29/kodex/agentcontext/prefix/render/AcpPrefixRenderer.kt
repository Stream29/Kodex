package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix

// The host loads AGENTS.md and Skills. Keep the append stable across new, resume and load.
public actual fun AgentContextPrefix.renderAcp(): String = listOf(
    KodexCliInstructions,
    AcpInstructions,
    sessionMeta.renderIdentity(),
).joinToString("\n\n")

private val AcpInstructions = buildString {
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
