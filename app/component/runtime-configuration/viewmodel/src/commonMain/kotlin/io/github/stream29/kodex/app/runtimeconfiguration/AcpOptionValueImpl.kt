package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption

public actual fun AcpConfigOption.displayChoices(
    extraValues: List<String>,
    fixedMenuLabels: List<String>,
    fixedButtonLabels: List<String>,
    menuText: (String) -> String,
    buttonText: ((String) -> String)?,
): List<AcpConfigChoice> {
    if (!isAcpModelOption()) {
        return options.map { choice -> choice.copy(name = choice.name.ifBlank { choice.value }) }
    }
    val rowsByValue = LinkedHashMap<String, MutableList<AcpConfigChoice>>()
    for (choice in options) {
        rowsByValue.getOrPut(choice.value) { mutableListOf() }.add(choice)
    }
    for (value in extraValues) {
        if (value !in rowsByValue) {
            rowsByValue[value] = mutableListOf(AcpConfigChoice(value = value, name = ""))
        }
    }
    if (rowsByValue.isEmpty()) return emptyList()
    val base = LinkedHashMap<String, String>()
    val descriptions = HashMap<String, String?>()
    for ((value, rows) in rowsByValue) {
        val first = rows.first()
        val displayName = resolveDisplayName(first.name, value)
        base[value] = displayName
        descriptions[value] = if (rows.size == 1) first.description else mergeDescription(rows, displayName)
    }
    val button: ((String, String) -> String?)? = buttonText?.let { transform ->
        { _: String, label: String -> transform(label) }
    }
    val fullText: (String) -> String = { text -> menuText(foldAcpLineBreaks(text)) }
    val labels = allocateLabels(
        base = base,
        fullText = fullText,
        button = button,
        visible = menuText,
        fixedMenuKeys = fixedMenuLabels.map(menuText),
        fixedButtonKeys = buttonText?.let { transform -> fixedButtonLabels.map(transform) }.orEmpty(),
        identityText = ::foldAcpLineBreaks,
    )
    return rowsByValue.keys.map { value ->
        AcpConfigChoice(
            value = value,
            name = labels.getValue(value),
            description = descriptions[value],
        )
    }
}

private fun resolveDisplayName(name: String, value: String): String {
    if (name.isNotBlank()) return foldAcpLineBreaks(name)
    if (value.isNotBlank()) return foldAcpLineBreaks(value)
    return "\"${foldAcpLineBreaks(value)}\""
}

private fun mergeDescription(rows: List<AcpConfigChoice>, primaryName: String): String? {
    val lines = mutableListOf<String>()
    val seenNames = mutableSetOf(primaryName)
    for ((index, row) in rows.withIndex()) {
        if (index > 0 && row.name.isNotBlank()) {
            val name = foldAcpLineBreaks(row.name)
            if (seenNames.add(name)) lines.add(name)
        }
        row.description?.takeIf { it.isNotEmpty() }?.let { lines.add(it) }
    }
    return if (lines.isEmpty()) rows.first().description else lines.joinToString("\n")
}
