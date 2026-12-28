package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

/** One complete remote instruction document retained in canonical order. */
public data class AcpRemoteInstruction(
    public val source: String,
    public val text: String,
)

/** One complete deduplicated remote skill entry retained in canonical order. */
public data class AcpRemoteSkill(
    public val name: String,
    public val description: String,
    public val source: String,
)

/** Structured remote custom-root snapshot for managed ACP sessions. */
public data class AcpRemoteSnapshot(
    public val instructions: List<AcpRemoteInstruction> = emptyList(),
    public val skills: List<AcpRemoteSkill> = emptyList(),
    public val complete: Boolean,
) {
    public val isEmpty: Boolean
        get() = instructions.isEmpty() && skills.isEmpty()

    public val entryCount: Int
        get() = instructions.size + skills.size

    public val text: String
        get() = renderAcpRemoteEntries(instructions, skills)

    /** Returns a prefix keeping at most the first [count] entries (instructions before skills). */
    public fun prefixEntries(count: Int): AcpRemoteSnapshot {
        val bounded = count.coerceIn(0, entryCount)
        if (bounded == entryCount) return this
        val instructionCount = minOf(bounded, instructions.size)
        val skillCount = bounded - instructionCount
        return AcpRemoteSnapshot(
            instructions = instructions.take(instructionCount),
            skills = skills.take(skillCount),
            complete = false,
        )
    }
}

private fun renderAcpRemoteEntries(
    instructions: List<AcpRemoteInstruction>,
    skills: List<AcpRemoteSkill>,
): String {
    if (instructions.isEmpty() && skills.isEmpty()) return ""
    return buildString {
        if (instructions.isNotEmpty()) {
            append("<remote_instructions>\n")
            for ((index, instruction) in instructions.withIndex()) {
                if (index > 0) append("\n\n")
                append("<instruction source=\"")
                append(instruction.source.escapeRemoteXmlAttr())
                append("\">\n")
                append(instruction.text.escapeRemoteXmlText())
                append("\n</instruction>")
            }
            append("\n</remote_instructions>")
        }
        if (instructions.isNotEmpty() && skills.isNotEmpty()) {
            append("\n\n")
        }
        if (skills.isNotEmpty()) {
            append("<remote_skills_instructions>\n")
            append("## Remote Skills\n\n### Available skills\n")
            for (skill in skills) {
                append("- name: ")
                append(skill.name.escapeRemoteXmlText())
                append("\n  description: ")
                append(skill.description.escapeRemoteXmlText())
                append("\n  path: ")
                append(skill.source.escapeRemoteXmlText())
                append('\n')
            }
            append("</remote_skills_instructions>")
        }
    }
}

private fun String.escapeRemoteXmlText(): String = buildString(length) {
    for (ch in this@escapeRemoteXmlText) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}

private fun String.escapeRemoteXmlAttr(): String = buildString(length) {
    for (ch in this@escapeRemoteXmlAttr) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\r' -> append("&#13;")
            '\n' -> append("&#10;")
            else -> append(ch)
        }
    }
}

public fun interface AgentContextPrefixSource {
    /** Remote instructions can change without a settings or history commit. */
    public val hasRemoteWorkspace: Boolean get() = false

    public suspend fun resolve(
        settings: KodexAgentSettings,
        includeWorkspaceDocs: Boolean,
    ): AgentContextPrefix

    public suspend fun resolve(settings: KodexAgentSettings): AgentContextPrefix =
        resolve(settings, includeWorkspaceDocs = true)

    /** Resolves custom context roots hosted outside [settings]'s cwd environment without waiting. */
    public suspend fun resolveAcpRemote(settings: KodexAgentSettings): AcpRemoteSnapshot =
        AcpRemoteSnapshot(complete = true)
}
