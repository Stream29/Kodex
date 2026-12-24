package io.github.stream29.kodex.app.runtimeconfiguration

internal actual fun runtimeMenuText(text: String): String = hardLines(text)
internal actual val firstLineTrigger: Boolean = true
internal actual fun runtimeTriggerText(text: String): String = hardLines(text)
internal actual fun runtimeSummaryButtonText(text: String): String = text
