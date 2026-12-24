package io.github.stream29.kodex.app.runtimeconfiguration

/** Preserve option order and raw IDs; compare the text visible in this picker. */
public expect fun modelPickerLabels(
    base: Map<String, String>,
    triggerText: (String) -> String,
): Map<String, String>

public expect fun String.singleLineMenuText(): String
