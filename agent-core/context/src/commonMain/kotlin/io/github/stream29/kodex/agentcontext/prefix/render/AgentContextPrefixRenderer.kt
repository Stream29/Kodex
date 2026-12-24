package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentcontext.promptdsl.PromptXmlBuilder
import io.github.stream29.kodex.agentcontext.promptdsl.promptXml
import io.github.stream29.kodex.env.protocol.qualifiedCwdOrNull
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

public actual fun AgentContextPrefix.render(): String {
    val namedCwd = qualifiedCwd?.let { qualifiedCwdOrNull(it.environmentName, it.path) }
    return listOfNotNull(
        offlineContext?.render(),
        if (workingDirectoryMissing) renderMissingWorkingDirectory() else null,
        if (contextScanTruncated) promptXml {
            tag("degraded_context") {
                text(
                    "Workspace context is incomplete because the daemon reached a context scan limit, " +
                        "truncated project instructions to the 32 KiB budget, or skipped unreadable/invalid optional sources or skills. " +
                        "Some instructions or skills may be missing.",
                )
            }
        } else null,
        renderToolCliInstructions(),
        renderSharedPersistentInstructions(),
        if (agentPath.size >= 2) subagentHierarchyInstructions(agentPath) else null,
        availableSkills.takeIf { it.isNotEmpty() }?.render(),
        if (agentMd.isNotEmpty()) agentMd.render(namedCwd) else null,
        renderEnvironmentContext(namedCwd),
    ).filter { it.isNotBlank() }.joinToString("\n\n")
}

private fun RemoteContextScan.Offline.render(): String = promptXml {
    tag("degraded_context") {
        text("The bound kodex daemon is offline or disconnected. Its AGENTS.md and Skills were not loaded.")
        tag("online_environment_names") {
            if (onlineEnvironmentNames.isEmpty()) text("(none)")
            for (name in onlineEnvironmentNames) tag("environment_name") { text(name) }
        }
        text(
            "Report the blocker; do not try to switch daemons yourself. " +
                "The user can change the binding in the UI or from their local Operator CLI.",
        )
    }
}

private fun renderMissingWorkingDirectory(): String = promptXml {
    tag("degraded_context") {
        text(
            "Project context was not loaded because the configured working directory does not exist or is not a directory. " +
                "Restoring the original directory restores project context on the next scan. " +
                "Change the Agent's persistent working directory only with explicit user authorization. " +
                "If authorized, run `kodex agent config set --cwd :env:<env_name>:<path> --resume true` with an existing directory to switch and continue replying (use `--resume false` only if the turn should stop immediately).",
        )
    }
}

internal fun List<AvailableSkill>.render(): String {
    val skills = this
    return promptXml(indented = false) {
        tag("skills_instructions") {
            text("\n## Skills\n")
            text(SkillsIntro)
            text("\n### Available skills\n")
            skills.forEach { skill ->
                text("- name: ")
                text(skill.name)
                text("\n  description: ")
                text(skill.description)
                text("\n  path: ")
                text(skill.path.toString())
                text("\n")
            }
        }
    }
}

internal fun renderToolCliInstructions(): String =
    renderSharedKodexCliInstructions() + "\n\n" + renderBuiltInSessionRuntimeInstructions()

internal fun renderBuiltInSessionRuntimeInstructions(): String = buildString {
    appendLine("<built_in_session_runtime_instructions>")
    appendLine(
        "- Progress notes: report progress exclusively through `kodex agent commit`. " +
            "Never use assistant commentary for progress updates—even if the user asks for live updates, adjust commit timing rather than using commentary. " +
            "Group related work (typically ~8–20 tool calls, never exceeding ~25) and report the most useful new result in a short title " +
            "in the conversation's language using `kodex agent commit -m \"<short title>\"` (which folds the completed actions above; never wrap a commit in another commit). " +
            "Keep conditions that change the meaning; if you only found an implementation, name it without claiming it runs. " +
            "Prefer plain words and at most one code identifier; leave lists, evidence, and plans out. " +
            "Read the results first. Only chain `<command> && kodex agent commit -m \"<short title>\"` when the command's success establishes the stated outcome. " +
            "Don't narrate plans, unchanged checks, or each command. " +
            "This applies to all work types—reading, searching, code review, planning, editing, and verification. " +
            "Never go 3 consecutive tool batches without committing, and fold any remaining 4+ unfolded tools before your final answer, `kodex ask create`, or `await_event`. " +
            "When checks produce no new result, combine repeated checks rather than inventing a \"still checking\" note to meet the count.",
    )
    appendLine(
        "Use the direct model tools advertised in this request. " +
            "Match the user's conversation language in all user-visible text, even after English notices or tool outputs.",
    )
    appendLine(
        "- Use `spawn_terminal(cmd, name, timeout, notify_on_exit?, workdir?, shell?, max_output_tokens?)` to run shell commands. " +
            "The `timeout` is the initial wait in non-negative integer seconds; `0` starts the command without waiting. " +
            "If the wait times out, the process keeps running. With the default `notify_on_exit = true`, " +
            "a background terminal's exit is delivered automatically to your mailbox. " +
            "For daemons or long-running servers, use `timeout = 0, notify_on_exit = false`. " +
            "Pass `shell` with an available shell name from `<environment_context>` (`<shells>`) or `kodex shell list`, or omit it for the environment's default shell; `cmd` is interpreted directly by the selected `shell` (for example, pass Python or JavaScript source directly when `shell = \"python\"` or `\"node\"`, or raw target input for a derived shell without wrapping in a default POSIX shell).",
    )
    appendLine(
        "  Use `workdir` or explicit paths to work in another directory without changing the Agent's persistent cwd. " +
            "Run the `kodex` CLI inside `spawn_terminal`; its subprocesses automatically inherit " +
            "`KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, `KODEX_BACKEND_URL`, `KODEX_BACKEND_ID`, and `KODEX_BACKEND_TOKEN`. " +
            "Inspect local images with `read_media(path)`.",
    )
    appendLine(
        "- When work is pending, use `await_event(message, timeout, event_ids?)` with a short, single-line `message` " +
            "and a positive integer `timeout` in seconds—both `message` and `timeout` are always required. " +
            "Always pass `event_ids` for known targets (direct subagent `completion_event_id`, background terminal " +
            "`exited_event_id`, asynchronous question `resolved_event_id`, and cross-session events); explicit `event_ids` " +
            "do not block mailbox notifications (such as a child's question), do not cause duplicate delivery, and return " +
            "immediately if a listed event already occurred within its 24-hour retention window. " +
            "Omit `event_ids` only for a pure timed delay/recheck (such as an external process, CI, remote job, or retry backoff) " +
            "or when waiting for unknown mailbox notifications. " +
            "Any listed event, a mailbox notification, or the timeout can wake you. " +
            "Never run `kodex event await` in `spawn_terminal` to suspend your own turn, and do not use " +
            "`kodex schedule` or `sleep` for waiting or delayed follow-up checks. " +
            "End your response only when work is complete and you are waiting for the user's next turn. " +
            "Deliver the final result or blocker directly in the final answer without previewing progress in commentary first.",
    )
    appendLine(
        "- When a decision is needed, use `kodex ask create` asynchronously to state the question and its impact directly " +
            "(without preceding progress commentary), and pass its `resolved_event_id` in `event_ids` when calling `await_event` " +
            "to wait for that answer. Use `kodex ask get` to check the result.",
    )
    appendLine("- `kodex agent status --agent \"\$KODEX_AGENT_ID\"`: Read UTC time, Agent configuration, and context-window token budget.")
    append("</built_in_session_runtime_instructions>")
}

private const val SkillsIntro: String =
    "A skill is a set of local instructions stored in a `SKILL.md` file. Below is the list of skills available to the agent. Each entry includes a name, description, and path."
private const val AgentsMdOpeningMarker: String = "# AGENTS.md instructions"
private const val ProjectDocSeparator: String = "\n\n--- project-doc ---\n\n"

private fun AgentsMdInstructions.render(namedCwd: String?): String {
    val heading = buildString {
        append(AgentsMdOpeningMarker)
        if (projectInstructions.isNotEmpty() && namedCwd != null) {
            append(" for ")
            append(namedCwd)
        }
    }
    val instructions = buildString {
        append(globalInstructions.joinToString(separator = "\n\n") { instruction -> instruction.text })
        if (projectInstructions.isNotEmpty()) {
            if (globalInstructions.isNotEmpty()) append(ProjectDocSeparator)
            append(projectInstructions.joinToString(separator = "\n\n") { instruction -> instruction.text })
        }
    }

    return promptXml(indented = false) {
        text(heading)
        rawText("\n\n")
        tag("INSTRUCTIONS") {
            rawText("\n")
            rawText(instructions)
            rawText("\n")
        }
    }
}

private fun AgentsMdInstructions.isNotEmpty(): Boolean =
    globalInstructions.isNotEmpty() || projectInstructions.isNotEmpty()

private fun AgentContextPrefix.renderEnvironmentContext(namedCwd: String?): String = promptXml {
    tag("environment_context") {
        when {
            workingDirectoryMissing -> {
                text("Current cwd is unavailable.")
                if (namedCwd != null) tag("configured_cwd") { text(namedCwd) }
            }
            namedCwd != null -> tag("cwd") { text(namedCwd) }
            else -> text("Current cwd is unavailable: its registered environment name or directory is unavailable.")
        }
        if (availableShells.isNotEmpty()) {
            tag("shells") {
                for (shell in availableShells) {
                    tag("shell") { text(shell) }
                }
            }
        }
        render(TimeZone.currentSystemDefault())
        render(sessionMeta)
    }
}

private fun PromptXmlBuilder.render(timeZone: TimeZone) {
    tag("current_date") {
        text(Clock.System.now().toLocalDateTime(timeZone).date.toString())
    }
    tag("timezone") { text(timeZone.toString()) }
}

private fun PromptXmlBuilder.render(sessionMeta: AgentSessionMeta) {
    tag("current_session") {
        sessionMeta.agentId?.let { id ->
            tag("agent_id") { text(id.toString()) }
        }
        tag("name") { text(sessionMeta.name) }
    }
}
