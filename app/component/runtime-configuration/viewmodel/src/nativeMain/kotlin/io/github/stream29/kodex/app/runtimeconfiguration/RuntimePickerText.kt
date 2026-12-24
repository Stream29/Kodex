package io.github.stream29.kodex.app.runtimeconfiguration

internal actual fun runtimeMenuText(text: String): String = text.singleLineMenuText()
internal actual val firstLineTrigger: Boolean = false
internal actual fun runtimeTriggerText(text: String): String = hardLines(text)
internal actual fun runtimeSummaryButtonText(text: String): String = when {
    text.endsWith("▾") -> text
    text.isEmpty() -> "▾"
    else -> "$text ▾"
}
