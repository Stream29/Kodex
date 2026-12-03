package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.promptdsl.PromptXmlBuilder
import io.github.stream29.kodex.agentcontext.promptdsl.promptXml
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

public actual fun AgentContextPrefix.render(): List<ResponseItem.HistoryItem> {
    val developerSections = listOfNotNull(
        offlineContext?.render(),
        renderToolCliInstructions(requestUserInputMode),
        availableSkills.takeIf { it.isNotEmpty() }?.render(),
    )
    val contextualUserSections = buildList {
        if (agentMd.isNotEmpty()) {
            add(agentMd.render(cwd))
        }
        add(renderEnvironmentContext())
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
        tag("bound_environment_id") { text(boundEnvironmentId) }
        text("The bound kodex daemon is offline or disconnected. Its AGENTS.md and Skills were not loaded.")
        tag("online_environment_ids") {
            if (onlineEnvironmentIds.isEmpty()) text("(none)")
            for (id in onlineEnvironmentIds) tag("environment_id") { text(id) }
        }
        text(
            "If you are the root Agent and an appropriate daemon is online, call set_cwd with its " +
                "environment_id and an absolute directory on that daemon (or ~). Otherwise report the blocker.",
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

internal fun renderToolCliInstructions(mode: RequestUserInputMode): String = buildString {
    appendLine("<tool_cli_instructions>")
    appendLine("## Kodex Tool Surface & CLI")
    appendLine("Use the direct model tools advertised in this request. If `set_cwd` is available, use it to change the Agent's working directory.")
    appendLine("Every `exec_command` subprocess automatically inherits `KODEX_AGENT_ID` and `KODEX_HOME`. Use the `kodex` CLI inside `exec_command` for extended capabilities:")
    appendLine("- `kodex tool list`: List all built-in CLI tools and enabled MCP server tools (`<command>\\t<summary>`). Filter with `grep` and run `<command> --help` to inspect options or MCP JSON schemas.")
    appendLine("- `kodex terminal (list | read | write | kill)`: Inspect output, write stdin (`--stdin` / `--eof`), or terminate background shell sessions. Instead of polling, call `await_event` with `{\"events\":[{\"type\":\"terminal_exited\",\"session_id\":123},{\"type\":\"timeout\",\"duration_ms\":300000}]}`, replacing 123 with the terminal ID.")
    when (mode) {
        RequestUserInputMode.AskUser -> {
            appendLine("- `kodex ask (create | list | get)`: Create a non-blocking structured question (`--json` / `--stdin`), then wait for the response with `await_event` and `{\"events\":[{\"type\":\"ask_user_answered\"}]}`.")
            appendLine("- `kodex ask answer --agent ID ASK_ID --json JSON`: Pass through a user-provided answer; never invent one.")
        }
        RequestUserInputMode.NoQuestion -> {
            appendLine("- User questions are disabled (`NoQuestion` mode): do NOT ask the user questions or invoke external question prompts; proceed autonomously using the best evidence available.")
        }
    }
    appendLine("- `kodex schedule (create | list | delete)`: Manage persisted one-shot (`--delay-seconds` / `--at`) or recurring (`--cron`) schedules.")
    appendLine("- `kodex agent spawn --name NAME (--message TEXT | --stdin)`: Delegate a task to a direct child of the calling Agent in the current Session. Supply a self-contained task. If child creation is unavailable or rejected, report the blocker; do not fall back to `kodex session spawn`.")
    appendLine("- `kodex session spawn [--message TEXT | --stdin]`: Create an independent Session only when the user requests a separate line of work. Spawn inherits the calling Session's configuration and directory unless overridden. If you created a temporary Session, archive it after accepting its result.")
    appendLine("- `kodex session list`: Find existing Sessions.")
    appendLine("- `kodex agent status --agent \"\$KODEX_AGENT_ID\"`: Read UTC time, Agent configuration, and context-window token budget.")
    appendLine("- `kodex agent (submit | resume | stop | compact | clear-pending) --agent ID`: Target the Agent explicitly. Successful submit/resume means accepted, not completed.")
    appendLine("- `kodex agent complete [--agent ID]`: Explicitly mark this Agent (or `--agent ID`) completed; for a subagent, notifies its direct parent, and for a root Agent, archives its Session.")
    appendLine("- `kodex agent fork --agent ID`: Copy the specified Agent's current effective history into a new independent Session.")
    appendLine("- `kodex session (rename | archive | unarchive | delete) --agent <root_agent_id>`: Manage the specified Session. Delete is permanent and does not prompt.")
    appendLine("Session and Agent operations print one JSON receipt. If a write has an unknown outcome, inspect the target before trying again.")
    appendLine("- `kodex agent sql --schema`: Discover the selected local Backend's public query model. Pipe one small read-only query into `kodex agent sql --stdin`; check `truncated` before using the result as complete.")
    appendLine("- `kodex search`: Run web search (`-q <query>`) or full `SearchCommands` payloads (`--json` / `--stdin`).")
    appendLine("- `kodex image`: Generate or edit PNG images (`-p <prompt>`, repeatable `-i <path>`). Use `read_media(path)` to inspect local or generated images.")
    appendLine("- `kodex mcp (list | status | reconnect | enable | disable)` and `kodex <server> <tool> [--json <JSON> | --stdin]`: Manage MCP servers and invoke tools on enabled MCP servers.")
    append("</tool_cli_instructions>")
}

private const val SkillsIntro: String =
    "A skill is a set of local instructions stored in a `SKILL.md` file. Below is the list of skills available to the agent. Each entry includes a name, description, and path."
private const val AgentsMdOpeningMarker: String = "# AGENTS.md instructions"
private const val ProjectDocSeparator: String = "\n\n--- project-doc ---\n\n"

private fun AgentsMdInstructions.render(cwd: String): String {
    val heading = buildString {
        append(AgentsMdOpeningMarker)
        if (projectInstructions.isNotEmpty()) {
            append(" for ")
            append(cwd)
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
        rawText(heading)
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

private fun AgentContextPrefix.renderEnvironmentContext(): String = promptXml {
    tag("environment_context") {
        render(cwd)
        render(shell)
        render(TimeZone.currentSystemDefault())
        render(sessionMeta)
    }
}

private fun PromptXmlBuilder.render(cwd: String) {
    tag("cwd") { text(cwd) }
}

private fun PromptXmlBuilder.render(shell: Shell) {
    val name = when (shell.type) {
        ShellType.Sh -> "sh"
        ShellType.Bash -> "bash"
        ShellType.Zsh -> "zsh"
        ShellType.PowerShell -> "powershell"
        ShellType.Cmd -> "cmd"
    }
    tag("shell") { text(name) }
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
