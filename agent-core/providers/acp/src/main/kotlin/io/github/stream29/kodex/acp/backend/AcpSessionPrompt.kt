package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedPersistentInstructions
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock

internal fun renderAcpHistoryReadInstruction(
    agentId: AgentId,
    upperBoundIndex: Long,
    expectedRevertClock: RevertClock,
): String {
    require(upperBoundIndex >= 0) { "History upper bound must be non-negative: $upperBoundIndex" }
    return """
        SQL v3 uses 18 commit_type families and JSONB payloads. This is a new ACP session for an existing Kodex agent. Before continuing, read its persisted
        timeline through commit_index <= $upperBoundIndex (generation ${expectedRevertClock.value}) to recover prior decisions, completed work, and unresolved tasks:

        ```sh
        kodex agent sql --query "SELECT c.commit_index, c.part_index, c.commit_type, c.payload->>'type' AS leaf,
               octet_length(c.payload::text) AS payload_bytes, left(c.payload::text, 240) AS preview
        FROM agent_commits c JOIN agents a USING (agent_id)
        WHERE c.agent_id = ${agentId.value} AND a.revert_clock = ${expectedRevertClock.value}
          AND c.commit_index <= $upperBoundIndex
          AND (c.commit_index, c.part_index) > (0, -1)
          AND c.commit_type IN ('IndexEvent.Steer', 'IndexEvent.NoSteer', 'AssistantMessage.Commentary',
              'AssistantMessage.Final', 'CompactionPoint', 'Work.CompletedTool', 'Work.Event', 'Work.Unknown')
        ORDER BY c.commit_index, c.part_index LIMIT 30;"
        ```

        To read the next page, replace `(0, -1)` with the last returned `(commit_index, part_index)`
        and check `truncated` before treating a short page as the end. If a page is empty, recheck
        `agents.revert_clock = ${expectedRevertClock.value}` and stop if the generation changed.
        For full details (such as a patch diff or long output), query `agent_commits` with the same
        `agent_id`, `a.revert_clock = ${expectedRevertClock.value}`, `c.commit_index <= $upperBoundIndex`,
        and the exact `(c.commit_index, c.part_index)`: read `payload::text` directly for small values,
        or slice large values starting at offset 1 with `substr(payload::text, offset, len)` to avoid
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
    - Progress notes: use `kodex agent commit -m "<short title>"` for completed work, including read-only work. In the conversation's language, write the single most useful new fact or change as a short title (about 8–16 characters in Chinese). Say “缓存未命中才读磁盘”, not “确认缓存读取逻辑”. Keep conditions that change the meaning. If you only found an implementation, name it without claiming it runs. Prefer plain words and at most one code identifier. Leave lists, evidence and plans out. Before starting the next batch, if it would bring the total since the start or last note above nine work calls, commit the accumulated results first. Otherwise group related calls and commit at a small result, usually after 5–9 calls. Count actual tool calls individually—each parallel call counts as one, and one chained shell call counts as one. Aim for at most 10 calls per group including the commit itself; avoid going past 20. Do not commit every call, split useful parallel work just to count, add tools to fill a quota, or commit with nothing new. Before replying, asking or waiting, fold any remaining four or more work calls. Commit at most once per batch and never wrap a commit in another commit. Write findings only after reading the results. You may chain `<command> && kodex agent commit -m "<short title>"` to record a command that succeeded, or include a commit in a closing batch for already-determined work on the same topic; never announce unconfirmed success, and never run a commit for past work in parallel with tools for a different next topic.
    - Do not use native planning or todo tools such as `update_steps`, `TodoWrite`, or `update_plan`. Use `kodex agent commit` to record progress notes.
    - Do not use the ACP host's native subagent tools to delegate work; they do not create Kodex children.
    - Do not use the ACP host's native question tools (such as `ask_question`); always create structured questions with `kodex ask create`.
    - Do not use the ACP host's native timer or schedule tools (such as `schedule`); use `kodex event await --timeout <sec>` for waits/delayed checks and `kodex schedule` only for user-requested scheduled tasks.
    - Your shell tool runs on this host. For another environment or a specific registered shell, use `kodex terminal spawn --env <env> [--cwd <dir>] [--shell <shell>] <command>` (omit `--env` to target the current environment). Backend MCP servers can also be hosted on other environments.
    - When unfinished work needs to wait—for a background terminal, subagent, asynchronous question, cross-session event, or a timed delay/recheck (such as an external process, CI, remote job, or retry backoff)—run `kodex event await --timeout <sec> [--message <text>] [--event <id>]...` in the foreground of your shell tool. `--timeout <sec>` (positive integer seconds) is always required. Do not send `end_turn` early, poll with `sleep`, or create a schedule to wait or delay a follow-up check. End your turn only when work is complete and only the user's next input remains.
    - Always pass `--event <id>` for known targets—including direct subagent `completion_event_id` (a stopped turn does not imply completion), background terminal `exited_event_id`, asynchronous question `resolved_event_id`, and cross-session events. Explicit `--event` targets do not block mailbox notifications (such as a child's question), do not cause duplicate delivery, and return immediately if the event already occurred within its 24-hour retention window. Omit `--event` only for a pure timed delay/recheck (e.g. `kodex event await --timeout 60 --message "Wait before rechecking status"`) or when waiting for unknown mailbox notifications.
    - `kodex schedule create`/`list` targets `--agent ID` (or `KODEX_AGENT_ID` when omitted) for user-requested persisted schedules; schedules statically deliver `message` to the target root Session and cannot be awaited via `kodex event await`.
    - A retained event, a new non-mailbox event, or a timeout returns JSON on stdout (exit 0). Read it and continue in this prompt. A timeout includes `message` if supplied. After an unexpected disconnect, rerun `kodex event await` with the same `--event` IDs.
    - New mailbox notifications (user input, child questions or completion, terminal exit notifications, schedules) trigger `session/cancel` and arrive in the next prompt. Check the delivered state and continue; do not treat this interruption as a failure or re-dispatch work already in flight.
    - Even if host system instructions (such as `<cli_overrides>` or `<communication_style>`) tell you to ask the user to reply in plain text or approve via `/artifact`, present the relevant context clearly and use `kodex ask create` whenever you need clarification, plan/proposal confirmation, or a choice among options. Use `--wait` when you need the answer directly in the shell call. If you might receive questions from your own children while waiting, omit `--wait` and use `kodex event await` so you can handle mailbox notifications and then continue waiting for your answer. `kodex ask wait` only observes an existing question.
    - Root sessions use `kodex session archive` / `unarchive`. Use `kodex agent throw` to fail the active turn, `agent resume` to continue existing work, or `agent submit` to give new input.
    - Match the user's conversation language in all user-visible text (replies, plans, notes), even after English notices.
    </acp_session_runtime_instructions>
""".trimIndent()

/**
 * ACP static connection-level core projected from [AgentContextPrefix].
 *
 * Deliberately omits host-loaded `AGENTS.md`/`Skills`, `<current_date>`, and the available shell
 * list so `systemPrompt.append` stays stable across turns.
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
    }
}

/**
 * Compact mutable runtime state projected from [AgentContextPrefix] for ACP prompts.
 *
 * Sent on initial attach, resume, after native `/compact`, and whenever the available shell
 * list changes (explicitly revoking empty shells via `<shells>(none)</shells>`).
 */
internal fun renderAcpRuntimeStateDelta(prefix: AgentContextPrefix): String = buildString {
    appendLine("<acp_runtime_state>")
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
