package io.github.stream29.kodex.app.runtimeconfiguration

public actual fun RuntimeMenuOption.toEntry(
    canApplyAndResume: Boolean,
    onSelect: (RuntimeMenuSelection, Boolean) -> Unit,
): RuntimeMenuEntry = when (this) {
    is RuntimeMenuOption.Branch -> RuntimeMenuEntry.Branch(
        key = key,
        label = label,
        selected = selected,
        initialChildKey = initialChildKey,
        enabled = enabled,
        children = { children().map { it.toEntry(canApplyAndResume, onSelect) } },
        supportingText = description,
    )
    is RuntimeMenuOption.Leaf -> if (canApplyAndResume && selection is RuntimeMenuSelection.Configure) {
        RuntimeMenuEntry.Branch(
            key = key,
            label = label,
            selected = selected,
            enabled = enabled,
            initialChildKey = false,
            children = {
                listOf(
                    RuntimeMenuEntry.Command(false, "Apply only", false, enabled, { if (enabled) onSelect(selection, false) }),
                    RuntimeMenuEntry.Command(true, "Apply and resume", false, enabled, { if (enabled) onSelect(selection, true) }),
                )
            },
            supportingText = description,
        )
    } else RuntimeMenuEntry.Command(
        key = key,
        label = label,
        selected = selected,
        enabled = enabled,
        onSelect = { if (enabled) onSelect(selection, false) },
        supportingText = description,
    )
}
