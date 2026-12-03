package io.github.stream29.kodex.agentcontext.skill

import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import kotlinx.io.files.Path

internal data class SkillFrontmatter(val name: String, val description: String)

internal fun parseFrontmatter(contents: String, source: Path): SkillFrontmatter? {
    val lines = contents.lineSequence().toList()
    if (lines.firstOrNull()?.trim() != "---") return null
    val closing = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return null
    val fields = mutableMapOf<String, String>()
    var index = 1
    while (index < closing) {
        val line = lines[index++]
        val separator = line.indexOf(':')
        if (separator <= 0) continue
        val key = line.substring(0, separator).trim()
        val rawValue = line.substring(separator + 1).trim()
        fields[key] = if (rawValue == ">" || rawValue == "|") {
            val block = mutableListOf<String>()
            while (index < closing && lines[index].firstOrNull()?.isWhitespace() == true) {
                block += lines[index++].trim()
            }
            block.joinToString(if (rawValue == ">") " " else "\n")
        } else {
            rawValue.removeSurrounding("\"").removeSurrounding("'")
        }
    }
    val name = fields["name"]?.sanitizeSingleLine()?.takeIf(String::isNotEmpty)
        ?: source.parent?.name?.sanitizeSingleLine().orEmpty().ifEmpty { "skill" }
    val description = fields["description"]?.sanitizeSingleLine().orEmpty()
    if (name.length > 64 || description.isEmpty() || description.length > 1024) return null
    return SkillFrontmatter(name, description)
}

private fun String.sanitizeSingleLine(): String =
    splitToSequence(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")

internal val SkillScope.rank: Int
    get() = when (this) {
        SkillScope.Repo -> 0
        SkillScope.User -> 1
    }
