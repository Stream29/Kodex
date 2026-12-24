package io.github.stream29.kodex.app.runtimeconfiguration

public actual fun String.singleLineMenuText(): String =
    lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")

internal fun hardLines(text: String): String = text.lineSequence().joinToString("\n")

internal expect fun runtimeMenuText(text: String): String
internal expect fun runtimeTriggerText(text: String): String
internal expect fun runtimeSummaryButtonText(text: String): String
internal expect val firstLineTrigger: Boolean

public actual fun modelPickerLabels(
    base: Map<String, String>,
    triggerText: (String) -> String,
): Map<String, String> = allocateLabels(base, ::hardLines, visible = triggerText)

// The model and the assembled button are separate columns. A missing button key
// means this row cannot be selected with the current effort and tier.
internal fun allocateLabels(
    base: Map<String, String>,
    fullText: (String) -> String,
    button: ((String, String) -> String?)? = null,
    visible: (String) -> String = fullText,
    fixedMenuKeys: List<String> = emptyList(),
    fixedButtonKeys: List<String> = emptyList(),
    identityText: (String) -> String = { it },
): Map<String, String> {
    if (base.isEmpty()) return base
    fun collisions(labels: Map<String, String>, words: MutableSet<String>? = null): Set<String> {
        val fixedMenu = fixedMenuKeys.toSet()
        val fixedButton = fixedButtonKeys.toSet()
        if (words != null) {
            fixedMenu.forEach { words.add(it.substringBefore(' ')) }
            fixedButton.forEach { words.add(it.substringBefore(' ')) }
        }
        val models = mutableMapOf<String, String>()
        val buttons = mutableMapOf<String, String>()
        val conflicts = mutableSetOf<String>()
        fun record(column: MutableMap<String, String>, fixed: Set<String>, id: String, key: String) {
            words?.add(key.substringBefore(' '))
            if (key in fixed) conflicts.add(id)
            val previous = column.put(key, id) ?: return
            conflicts.add(previous)
            conflicts.add(id)
        }
        for ((id, label) in labels) {
            record(models, fixedMenu, id, visible(label))
            button?.invoke(id, label)?.let { record(buttons, fixedButton, id, it) }
        }
        return conflicts
    }

    val unlocked = collisions(base)
    if (unlocked.isEmpty()) return base
    val candidates = base.mapValues { (id, label) ->
        if (id !in unlocked) return@mapValues label
        val text = fullText(label)
        if (text == fullText(id) || text.endsWith(" " + fullText("($id)"))) label
        else "$label (${identityText(id)})"
    }
    // Reserve even later rows' first words before numbering in option order.
    val words = mutableSetOf<String>()
    val remaining = collisions(candidates, words)
    if (remaining.isEmpty()) return candidates
    var next = 1
    return candidates.mapValues { (id, label) ->
        if (id !in unlocked || id !in remaining) return@mapValues label
        while ("#$next" in words) next++
        "#${next++} $label"
    }
}
