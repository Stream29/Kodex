package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentcontext.promptdsl.PromptXmlBuilder
import io.github.stream29.kodex.agentcontext.promptdsl.promptXml
import io.github.stream29.kodex.env.workspace.qualifiedCwdOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

public actual fun AgentContextPrefix.render(): List<ResponseItem.HistoryItem> {
    val namedCwd = qualifiedCwd?.let { qualifiedCwdOrNull(it.environmentName, it.path) }
    val developerSections = listOfNotNull(
        offlineContext?.render(),
        if (workingDirectoryMissing) renderMissingWorkingDirectory() else null,
        if (contextScanTruncated) promptXml {
            tag("degraded_context") {
                text("The daemon reached a context scan limit. Some instructions or skills may be missing.")
            }
        } else null,
        renderToolCliInstructions(requestUserInputMode),
        renderSharedPersistentInstructions(),
        if (agentPath.size >= 2) subagentHierarchyInstructions(agentPath) else null,
        availableSkills.takeIf { it.isNotEmpty() }?.render(),
    )
    val contextualUserSections = buildList {
        if (agentMd.isNotEmpty()) {
            add(agentMd.render(namedCwd))
        }
        add(renderEnvironmentContext(namedCwd))
    }

    return buildList {
        if (developerSections.isNotEmpty()) {
            add(
                ResponseItem.Message(
                    role = MessageRole.Developer,
                    content = developerSections.map(ContentItem::InputText),
                ),
            )
        }
        if (contextualUserSections.isNotEmpty()) {
            add(
                ResponseItem.Message(
                    role = MessageRole.User,
                    content = contextualUserSections.map(ContentItem::InputText),
                ),
            )
        }
    }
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
                "If authorized, use `kodex agent config set --cwd <env_name>:<path>` with an existing directory.",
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

internal fun renderToolCliInstructions(mode: RequestUserInputMode): String =
    renderSharedKodexCliInstructions() + "\n\n" + renderBuiltInSessionRuntimeInstructions(mode)

internal fun renderBuiltInSessionRuntimeInstructions(mode: RequestUserInputMode): String = buildString {
    appendLine("<built_in_session_runtime_instructions>")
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
            "Pass `shell` with an available shell name from `<environment_context>` (`<shells>`) or `kodex shell list`, or omit it for the environment's default shell; `cmd` is interpreted directly by the selected `shell` (for example, pass Python source directly when `shell = \"python\"`, or commands for a registered/derived shell without wrapping in a default POSIX shell).",
    )
    appendLine(
        "  Use `workdir` or explicit paths to work in another directory without changing the Agent's persistent cwd. " +
            "Run the `kodex` CLI inside `spawn_terminal`; its subprocesses automatically inherit `KODEX_AGENT_ID` and `KODEX_HOME`. " +
            "Inspect local images with `read_media(path)`.",
    )
    appendLine(
        "- When work is pending, use `await_event(message, timeout, event_ids?)` with a short, single-line `message` " +
            "and a positive integer `timeout` in seconds. Omit `event_ids` for your own mailbox notifications " +
            "(background terminal exit, subagent completion, asynchronous answer, or schedule trigger). " +
            "For other events, including cross-session events, add the returned event IDs in `event_ids`. " +
            "Any listed event, a mailbox notification, or the timeout can wake you. " +
            "Never run `kodex event await` in `spawn_terminal` or another shell to suspend your own turn. " +
            "End your response instead only when work is complete and you are waiting for the user's next turn.",
    )
    when (mode) {
        RequestUserInputMode.AskUser -> {
            appendLine(
                "- Use `kodex ask create` to ask asynchronously, then `await_event` for the mailbox answer. " +
                    "See `kodex ask create --help` for the JSON fields and examples. " +
                    "If the outcome is unknown, inspect existing questions with `kodex ask list` or `kodex ask get` before creating another. " +
                    "In scripts, `kodex ask create --wait` returns the answer directly; `kodex ask wait` only observes an existing question.",
            )
            appendLine(
                "- Pass through a user-provided answer with `kodex ask answer ASK-ID --expected-epoch EPOCH --json JSON`; never invent one. " +
                    "Use the full `ask_id` (`AGENT:LOCAL`) and `expected_epoch` from the same question. See `kodex ask answer --help` for the answer JSON.",
            )
        }
        RequestUserInputMode.NoQuestion -> {
            appendLine("- User questions are disabled (`NoQuestion` mode): do NOT ask the user questions or invoke external question prompts; proceed autonomously within existing authorization.")
        }
    }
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
