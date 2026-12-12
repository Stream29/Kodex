package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.*

@Composable
public actual fun UiTextInput(
    text: String,
    onChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    autoFocus: Boolean,
    onSubmit: () -> Unit,
) {
    val input = remember { TextInputCursorState(text) }
    val cursor = input.project(text, enabled)
    UiEditor(
        text = text,
        cursorOffset = cursor,
        onChange = { value, offset ->
            val singleLine = collapseSingleLineBreaks(value)
            val safeOffset = offset.coerceIn(0, singleLine.length)
            if (input.observe(singleLine, safeOffset)) onChange(singleLine)
            null
        },
        onSubmit = { _, _ -> onSubmit() },
        label = label,
        enabled = enabled,
        autoFocus = autoFocus,
        multiline = false,
        maximumLines = 1,
    )
}

internal fun collapseSingleLineBreaks(text: String): String {
    if ('\n' !in text && '\r' !in text) return text
    val trimmed = text.trim { it == '\n' || it == '\r' }
    if (trimmed.isEmpty()) return ""
    return buildString(trimmed.length) {
        var pendingBreak = false
        for (character in trimmed) {
            if (character == '\n' || character == '\r') {
                pendingBreak = true
            } else {
                if (pendingBreak) {
                    append(' ')
                    pendingBreak = false
                }
                append(character)
            }
        }
    }
}

/** Cursor and event fingerprints only; the owner's text is always what the field renders. */
internal class TextInputCursorState(initialText: String) {
    private var cursor by mutableIntStateOf(initialText.length)
    private var externalText = initialText
    private var observedText = initialText

    fun project(text: String, enabled: Boolean = true): Int {
        if (text != externalText) {
            externalText = text
            observedText = text
        }
        if (!enabled) observedText = text
        return cursor.coerceIn(0, text.length)
    }

    fun observe(text: String, cursor: Int): Boolean {
        this.cursor = cursor
        if (text == observedText) return false
        observedText = text
        return true
    }
}
