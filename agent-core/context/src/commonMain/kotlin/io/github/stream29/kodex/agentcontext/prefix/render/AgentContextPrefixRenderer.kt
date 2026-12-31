package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.BuiltInInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.KodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.promptdsl.PromptXmlBuilder
import io.github.stream29.kodex.agentcontext.promptdsl.promptXml
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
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
                text(formatContextPath(skill.environmentId, skill.environmentName, skill.path.toString()))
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
    ) { instruction ->
        if (instruction.environmentId.isNullOrBlank() && instruction.environmentName.isNullOrBlank()) {
            instruction.text
        } else {
            val label = formatContextPath(
                instruction.environmentId,
                instruction.environmentName,
                instruction.source.toString(),
            )
            "Source: $label\n${instruction.text}"
        }
    }
}

private fun formatContextPath(
    environmentId: String?,
    environmentName: String?,
    path: String,
): String {
    val label = environmentName?.takeIf(String::isNotBlank)
        ?: UnknownEnvironmentLabel.takeIf { !environmentId.isNullOrBlank() }
    return formatEnvironmentDirectory(label, path)
}

private fun AgentContextPrefix.renderEnvironmentContext(): String = promptXml {
    tag("environment_context") {
        tag("cwd") { text(formatEnvironmentDirectory(qualifiedCwd.environmentName, qualifiedCwd.path)) }
        if (availableShells.isNotEmpty()) {
            tag("interpreters") {
                for (interpreter in availableShells) {
                    tag("interpreter") { text(interpreter) }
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
