package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedPersistentInstructions
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.RequestUserInputMode

internal fun renderAcpHistoryReadInstruction(
    agentId: AgentId,
    upperBoundIndex: Int,
    expectedRevertClock: RevertClock,
): String {
    require(upperBoundIndex >= 0) { "History upper bound must be non-negative: $upperBoundIndex" }
    return """
        This is a new ACP session for an existing Kodex agent. Before continuing, read its persisted
        timeline through commit_index <= $upperBoundIndex (generation ${expectedRevertClock.value}) to recover prior decisions, completed work, and unresolved tasks:

        ```sh
        kodex agent sql --stdin <<'SQL'
        SELECT c.commit_index, c.ordinal, c.type,
               octet_length(c.payload_json) AS payload_bytes, left(c.payload_json, 240) AS preview
        FROM agent_commits c JOIN agents a USING (agent_id)
        WHERE c.agent_id = ${agentId.value} AND a.revert_clock = ${expectedRevertClock.value}
          AND c.commit_index <= $upperBoundIndex
          AND (c.commit_index, c.ordinal) > (-1, -1)
          AND c.type NOT IN ('reasoning', 'settings_snapshot', 'unstable_snapshot', 'ask_user_snapshot',
                             'continuation', 'continuation_invalid', 'llm_request_meta_usage',
                             'llm_request_meta_initialization', 'llm_request_meta_compaction', 'llm_request_meta_response')
        ORDER BY c.commit_index, c.ordinal LIMIT 30;
        SQL
        ```

        To read the next page, replace `(-1, -1)` with the last returned `(commit_index, ordinal)`
        and check `truncated` before treating a short page as the end. If a page is empty, recheck
        `agents.revert_clock = ${expectedRevertClock.value}` and stop if the generation changed.
        For full details (such as a patch diff or long output), query `agent_commits` with the same
        `agent_id`, `a.revert_clock = ${expectedRevertClock.value}`, `c.commit_index <= $upperBoundIndex`,
        and the exact `(c.commit_index, c.ordinal)`: read `payload_json` directly for small values,
        or slice large values starting at offset 1 with `substr(payload_json, offset, len)` to avoid
        `VALUE_TOO_LARGE` and `maxResultBytes`. Use `kodex agent sql --schema` for the schema.
        Continue from the recorded state in the conversation's language without rerunning completed work.
    """.trimIndent()
}

// The external session ID is negotiated during session/new or session/resume. Refer to environment
// variables so new and resume can send the same append text without baking IDs or credentials into
// the prompt.
internal fun renderAcpSessionRuntimeInstructions(): String = """
    <acp_session_runtime_instructions>
    Run `kodex` using your shell tool. Subprocesses inherit `KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, `KODEX_BACKEND_URL`, and `KODEX_BACKEND_TOKEN`.
    - Do not use the ACP host's native subagent tools to delegate work; they do not create Kodex children.
    - Your shell tool runs on this host. For another environment or a specific registered shell, use `kodex terminal spawn --env <env> [--cwd <dir>] [--shell <shell>] <command>` (omit `--env` to target the current environment). Backend MCP servers can also be hosted on other environments.
    - `kodex schedule create`/`list` uses `KODEX_AGENT_ID` when no `--agent` is given.
    - When unfinished work depends on a background terminal, subagent, schedule trigger or cross-session event, run `kodex event await --timeout <sec> [--message <text>] [--event <id>]...` in the foreground of your shell tool. Do not send `end_turn` early or poll with `sleep`. End your turn instead when work is complete and only the user's next input remains.
    - For your own notifications, use e.g. `kodex event await --timeout 60`. Add `--event <id>` for each extra target, including events from other sessions. For subagent completion, use `completion_event_id`; a stopped turn does not imply completion.
    - When an event arrives, the host interrupts the wait with `session/cancel` and delivers the result in the next prompt. This is normal stop and resume. Check the delivered state and continue; do not treat the interruption as a failure or re-dispatch work already in flight.
    - `agent complete` and `agent reopen` apply only to subagents; root sessions use `kodex session archive` / `unarchive`.
    - Before a new step or tool call, record a concise progress note in the conversation's language: `kodex agent commit -m "<note>"` (in shell, prepend `kodex agent commit -m "<note>" && <command>`).
    - Match the user's conversation language in all user-visible text (replies, plans, notes), even after English notices.
    - Do not put `kodex agent commit` in the same parallel tool batch as fast local file tools such as `read_file` or `edit_file`. Wait for the note to be recorded so the actions appear under the right step.
    - Do not wrap `kodex agent commit` itself in another commit.
    </acp_session_runtime_instructions>
""".trimIndent()

/**
 * ACP static connection-level core projected from [AgentContextPrefix].
 *
 * Deliberately omits host-loaded `AGENTS.md`/`Skills`, `<current_date>`, and mutable runtime state
 * (`requestUserInputMode`, `availableShells`) so `systemPrompt.append` stays stable across turns.
 */
internal fun renderAcpSystemPromptAppend(prefix: AgentContextPrefix): String =
    renderAcpSystemPromptAppend(prefix.agentPath)

internal fun renderAcpSystemPromptAppend(agentPath: List<Int>): String = buildString {
    append(renderSharedKodexCliInstructions())
    append("\n\n")
    append(renderAcpSessionRuntimeInstructions())
    append("\n\n")
    append(renderSharedPersistentInstructions())
    if (agentPath.size >= 2) {
        append("\n\n")
        append(subagentHierarchyInstructions(agentPath))
        append("\n\n")
        append(
            "Send your full final reply first. Then run `kodex agent complete --success` or " +
                "`kodex agent complete --failure --reason \"<reason>\"` in your shell tool. " +
                "Completion marks your delegated task and notifies your parent without stopping running work or closing the ACP session. " +
                "A text-only reply does not notify your parent. " +
                "Omit `--agent` so the command uses your own invocation.",
        )
    }
}

/**
 * Compact mutable runtime state projected from [AgentContextPrefix] for ACP prompts.
 *
 * Sent on initial attach, resume, after native `/compact`, and whenever question policy or the
 * available shell list changes (explicitly revoking empty shells via `<shells>(none)</shells>`).
 */
internal fun renderAcpRuntimeStateDelta(prefix: AgentContextPrefix): String = buildString {
    appendLine("<acp_runtime_state>")
    when (prefix.requestUserInputMode) {
        RequestUserInputMode.AskUser -> {
            appendLine(
                "- User questions are enabled (`AskUser` mode). See `kodex ask create --help` for the JSON fields and examples. " +
                    "Use `kodex ask create --wait` when the call needs the answer directly; `kodex ask wait` only observes an existing question. " +
                    "Without `--wait`, `kodex ask create` delivers the answer through your mailbox. " +
                    "If your host actually offers `ask_question`, you may use its own input format for an asynchronous question; the answer comes through the mailbox, not as a direct tool result. " +
                    "If the outcome is unknown, inspect `kodex ask list` or `kodex ask get` before creating another question; switching tools can create a duplicate. " +
                    "If asking is denied, do not retry through another tool.",
            )
        }
        RequestUserInputMode.NoQuestion -> {
            appendLine(
                "- User questions are disabled (`NoQuestion` mode): do NOT ask the user questions and do NOT invoke any user-question CLI command or host-native question tool; proceed autonomously within existing authorization.",
            )
        }
    }
    if (prefix.availableShells.isEmpty()) {
        appendLine("<shells>(none)</shells>")
    } else {
        appendLine("<shells>")
        for (shell in prefix.availableShells) {
            append("  <shell>")
            append(escapeAcpXmlText(shell))
            appendLine("</shell>")
        }
        appendLine("</shells>")
    }
    append("</acp_runtime_state>")
}

internal fun renderAcpSubagentCompletionRequiredPrompt(mode: RequestUserInputMode): String = when (mode) {
    RequestUserInputMode.AskUser -> renderSubagentCompletionRequiredPrompt(
        waitingAction = "`kodex event await --timeout <sec>` for events or `kodex ask create --wait` for a new question",
        allowUserInput = true,
    )
    RequestUserInputMode.NoQuestion -> renderSubagentCompletionRequiredPrompt(
        waitingAction = "`kodex event await --timeout <sec>`",
        allowUserInput = false,
    )
}

private fun escapeAcpXmlText(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}
