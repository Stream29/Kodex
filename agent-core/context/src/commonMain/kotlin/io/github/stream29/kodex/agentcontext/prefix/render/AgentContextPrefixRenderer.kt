package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.promptdsl.PromptXmlBuilder
import io.github.stream29.kodex.agentcontext.promptdsl.promptXml
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

public actual fun AgentContextPrefix.renderBuiltIn(): String = listOfNotNull(
    KodexCliInstructions,
    BuiltInInstructions,
    sessionMeta.renderIdentity(),
    availableSkills.renderSkills(),
    agentMd.renderAgentsMd(),
    renderEnvironmentContext(),
).filter { it.isNotBlank() }.joinToString("\n\n")

private val BuiltInInstructions = buildString {
    appendLine("<built_in_session_runtime_instructions>")
    appendProgressInstructions()
    appendAgentInstructions()
    appendLine("- Use `spawn_terminal(cmd, name, timeout, notify_on_exit?, workdir?, shell?, max_output_tokens?)` with the correct `shell` and combine related operations in one call.")
    appendLine("- When work is pending, use `await_event(message, timeout, event_ids?)`. Always provide a short, single-line `message` and a positive integer `timeout` in seconds.")
    appendWaitTargets("event_ids")
    appendLine("  Any listed event, a mailbox notification, or the timeout can wake you. Never run `kodex event await` in `spawn_terminal` to suspend your own turn.")
    appendQuestionInstructions("await_event")
    appendSessionInstructions()
    append("</built_in_session_runtime_instructions>")
}

private fun List<AvailableSkill>.renderSkills(): String? {
    if (isEmpty()) return null
    val skills = this
    return promptXml(indented = false) {
        tag("skills_instructions") {
            text("\n## Skills\n")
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

private fun List<AgentsMdInstruction>.renderAgentsMd(): String? {
    if (isEmpty()) return null
    return joinToString(
        separator = "\n\n",
        prefix = "# AGENTS.md instructions\n\n<INSTRUCTIONS>\n",
        postfix = "\n</INSTRUCTIONS>",
    ) { it.text }
}

private fun AgentContextPrefix.renderEnvironmentContext(): String = promptXml {
    tag("environment_context") {
        tag("cwd") { text(formatEnvironmentDirectory(qualifiedCwd.environmentName, qualifiedCwd.path)) }
        if (availableShells.isNotEmpty()) {
            tag("shells") {
                for (shell in availableShells) {
                    tag("shell") { text(shell) }
                }
            }
        }
        render(TimeZone.currentSystemDefault())
        if (sessionMeta.name.isNotBlank()) {
            tag("current_session") { tag("name") { text(sessionMeta.name) } }
        }
    }
}

private fun PromptXmlBuilder.render(timeZone: TimeZone) {
    tag("current_date") {
        text(Clock.System.now().toLocalDateTime(timeZone).date.toString())
    }
    tag("timezone") { text(timeZone.toString()) }
}
